package com.implmind.server.document.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.implmind.server.TestFiles;
import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.document.UploadProperties;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 上传校验和落盘（ADR 0012）：不依赖 Spring、数据库和 Redis。 */
class UploadStorageTest {

  @TempDir Path root;
  UploadStorage storage;

  @BeforeEach
  void setUp() {
    storage = new UploadStorage(new UploadProperties(root, 1)); // 上限 1MB，边界好测
  }

  // ------------------------------------------------------------------ 辅助

  private UploadStorage.Inspected inspect(String name, byte[] data) throws IOException {
    return storage.inspect(name, new ByteArrayInputStream(data), 7);
  }

  private void assertRejected(String name, byte[] data, ErrorCode expected) {
    assertThatThrownBy(() -> inspect(name, data))
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(expected));
  }

  private long filesLeft() throws IOException {
    try (Stream<Path> files = Files.walk(root)) {
      return files.filter(Files::isRegularFile).count();
    }
  }

  // ------------------------------------------------------------------ 通过的文件

  @Test
  void aPdfIsInspectedWithItsSizeAndSha256() throws Exception {
    byte[] data = TestFiles.pdf();

    UploadStorage.Inspected result = inspect("Manual.PDF", data);

    assertThat(result.fileName()).isEqualTo("Manual.PDF");
    assertThat(result.type()).isEqualTo("pdf"); // 扩展名大小写不敏感，类型统一小写
    assertThat(result.size()).isEqualTo(data.length);
    assertThat(result.sha256())
        .isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)))
        .matches("[0-9a-f]{64}");
    assertThat(Files.readAllBytes(result.tempFile())).isEqualTo(data);
    assertThat(result.tempFile().getParent()).isEqualTo(root.resolve("7"));
  }

  @Test
  void aDocxWithTheTwoRequiredPartsIsAccepted() throws Exception {
    assertThat(inspect("a.docx", TestFiles.docx()).type()).isEqualTo("docx");
  }

  @Test
  void markdownMayHaveABomAndNonAsciiText() throws Exception {
    byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    byte[] text = "# 部署手册\n\n先停止服务。\n".getBytes(StandardCharsets.UTF_8);
    byte[] withBom = new byte[bom.length + text.length];
    System.arraycopy(bom, 0, withBom, 0, bom.length);
    System.arraycopy(text, 0, withBom, bom.length, text.length);

    assertThat(inspect("a.md", withBom).type()).isEqualTo("md");
    assertThat(inspect("b.md", text).type()).isEqualTo("md");
  }

  @Test
  void aLargeMarkdownFileIsDecodedAcrossBufferBoundaries() throws Exception {
    // 多字节字符正好跨在读缓冲区的边界上，不能被误判为非法 UTF-8
    byte[] data = "汉".repeat(300_000).getBytes(StandardCharsets.UTF_8); // 约 900KB
    assertThat(data.length).isLessThan(1024 * 1024);
    assertThat(inspect("big.md", data).size()).isEqualTo(data.length);
  }

  // ------------------------------------------------------------------ 内容和扩展名要一致

  @Test
  void aPdfExtensionNeedsThePdfHeader() throws Exception {
    assertRejected("a.pdf", "PNG\n".getBytes(), ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertRejected("a.pdf", " %PDF-1.4".getBytes(), ErrorCode.UNSUPPORTED_FILE_TYPE); // 前面多一个空格
    assertRejected("a.pdf", "%PDF".getBytes(), ErrorCode.UNSUPPORTED_FILE_TYPE); // 缺少连字符
    assertThat(filesLeft()).isZero();
  }

  @Test
  void aDocxMustBeAZipWithTheWordParts() throws Exception {
    assertRejected("a.docx", TestFiles.pdf(), ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertRejected(
        "a.docx",
        "PK\u0003\u0004garbage".getBytes(StandardCharsets.ISO_8859_1),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    // 任何 ZIP 都以 PK 开头：xlsx、普通压缩包改个扩展名不能通过
    assertRejected(
        "a.docx",
        TestFiles.zip("xl/workbook.xml", "[Content_Types].xml"),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertRejected("a.docx", TestFiles.zip("a.txt"), ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertRejected("a.docx", TestFiles.zip("word/document.xml"), ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertRejected("a.docx", TestFiles.zip("[Content_Types].xml"), ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertThat(filesLeft()).isZero();
  }

  @Test
  void aZipWithJunkInFrontIsNotADocxEvenThoughZipReadersAcceptIt() throws Exception {
    // ZIP 的目录在文件末尾，前面加任意内容仍然能被 ZIP 读取器打开；真正的 .docx 总是以 PK 开头
    byte[] junk = "junk".getBytes(StandardCharsets.US_ASCII);
    byte[] real = TestFiles.docx();
    byte[] prefixed = new byte[junk.length + real.length];
    System.arraycopy(junk, 0, prefixed, 0, junk.length);
    System.arraycopy(real, 0, prefixed, junk.length, real.length);
    assertRejected("a.docx", prefixed, ErrorCode.UNSUPPORTED_FILE_TYPE);
  }

  @Test
  void aDocxWithTooManyEntriesIsRefusedWithoutBeingExtracted() throws Exception {
    String[] names = new String[10_001];
    names[0] = "[Content_Types].xml";
    names[1] = "word/document.xml";
    for (int i = 2; i < names.length; i++) {
      names[i] = "f" + i;
    }
    assertRejected("a.docx", TestFiles.zip(names), ErrorCode.UNSUPPORTED_FILE_TYPE);

    String[] atTheLimit = new String[10_000];
    atTheLimit[0] = "[Content_Types].xml";
    atTheLimit[1] = "word/document.xml";
    for (int i = 2; i < atTheLimit.length; i++) {
      atTheLimit[i] = "f" + i;
    }
    assertThat(inspect("ok.docx", TestFiles.zip(atTheLimit)).type()).isEqualTo("docx");
  }

  @Test
  void markdownMustBeValidUtf8WithoutNulBytes() throws Exception {
    assertRejected(
        "a.md",
        new byte[] {'#', ' ', (byte) 0xFF, (byte) 0xFE, 'x'},
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertRejected("a.md", new byte[] {'a', 0, 'b'}, ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertRejected("a.md", TestFiles.docx(), ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertRejected(
        "a.md", new byte[] {(byte) 0xE6, (byte) 0xB1}, ErrorCode.UNSUPPORTED_FILE_TYPE); // 被截断的汉字
    assertThat(filesLeft()).isZero();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "a.txt",
        "a.exe",
        "a",
        "a.",
        "a.pdf.exe",
        ".pdf.bak",
        "a.doc",
        "a.markdown",
        "pdf"
      })
  void onlyPdfDocxAndMdExtensionsAreAccepted(String name) {
    assertRejected(name, TestFiles.pdf(), ErrorCode.UNSUPPORTED_FILE_TYPE);
  }

  // ------------------------------------------------------------------ 大小

  @Test
  void theSizeLimitIsExactlyOneMegabyteHere() throws Exception {
    byte[] atLimit = new byte[1024 * 1024];
    java.util.Arrays.fill(atLimit, (byte) 'a');
    assertThat(inspect("a.md", atLimit).size()).isEqualTo(1024 * 1024);

    byte[] over = new byte[1024 * 1024 + 1];
    java.util.Arrays.fill(over, (byte) 'a');
    assertRejected("b.md", over, ErrorCode.FILE_TOO_LARGE);
  }

  @Test
  void theLimitDoesNotTrustAnyDeclaredLengthAndStopsReadingEarly() throws Exception {
    long[] bytesRead = {0};
    java.io.InputStream endless =
        new java.io.InputStream() {
          @Override
          public int read() {
            bytesRead[0]++;
            return 'a';
          }

          @Override
          public int read(byte[] b, int off, int len) {
            java.util.Arrays.fill(b, off, off + len, (byte) 'a');
            bytesRead[0] += len;
            return len;
          }
        };
    assertThatThrownBy(() -> storage.inspect("a.md", endless, 7))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.FILE_TOO_LARGE));
    assertThat(bytesRead[0]).isLessThan(1024 * 1024 + 128 * 1024); // 超限之后立刻停止
    assertThat(filesLeft()).isZero();
  }

  @Test
  void anEmptyFileIsRejectedAs40001() {
    assertThatThrownBy(() -> inspect("a.md", new byte[0]))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
  }

  // ------------------------------------------------------------------ 文件名

  @Test
  void pathsAreStrippedFromTheFileName() {
    assertThat(UploadStorage.sanitizeName("../../etc/passwd.md")).isEqualTo("passwd.md");
    assertThat(UploadStorage.sanitizeName("C:\\Users\\a\\manual.pdf")).isEqualTo("manual.pdf");
    assertThat(UploadStorage.sanitizeName("/abs/path/x.docx")).isEqualTo("x.docx");
    assertThat(UploadStorage.sanitizeName("a/b\\c/d.md")).isEqualTo("d.md");
  }

  @Test
  void controlAndBidirectionalCharactersAreRemovedButTextIsKept() {
    assertThat(UploadStorage.sanitizeName("a\u0000b\nc\td.md")).isEqualTo("abcd.md");
    // U+202E（从右向左覆盖）能让 "invoice‮fdp.exe" 显示成 "invoiceexe.pdf"
    assertThat(UploadStorage.sanitizeName("invoice\u202Efdp.exe.md"))
        .isEqualTo("invoicefdp.exe.md");
    assertThat(UploadStorage.sanitizeName("  部署手册 v2.md  ")).isEqualTo("部署手册 v2.md");
    assertThat(UploadStorage.sanitizeName("a\u200Bb.md")).isEqualTo("ab.md"); // 零宽空格
  }

  @Test
  void theNameLimitCountsCodePointsSoEmojiAreNotDoubleCounted() {
    // 一个表情是两个 Java char（代理对），但只是一个字符：255 个字符的名字不能被误判为过长
    String name = "😀".repeat(252) + ".md";
    assertThat(UploadStorage.sanitizeName(name)).isEqualTo(name);
  }

  @Test
  void anEmptyOrOnlyInvisibleNameIsRejected() {
    for (String name : new String[] {null, "", "   ", "dir/", "\u0000\u0001", "\u202E"}) {
      assertThatThrownBy(() -> UploadStorage.sanitizeName(name))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
    }
  }

  @Test
  void theNameLimitCountsCharactersNotBytes() {
    assertThat(UploadStorage.sanitizeName("名".repeat(251) + ".md")).hasSize(254);
    String exactly255 = "名".repeat(252) + ".md";
    assertThat(UploadStorage.sanitizeName(exactly255)).isEqualTo(exactly255);
    assertThatThrownBy(() -> UploadStorage.sanitizeName("名".repeat(253) + ".md"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
  }

  // ------------------------------------------------------------------ 落盘

  @Test
  void theStoredFileIsReadableByTheGroupSoThePythonContainerCanReadIt() throws Exception {
    // 默认的临时文件是 rw-------，改名后保留：另一个用户（容器）读不了（ADR 0016 I4）
    UploadStorage.Inspected upload = inspect("a.pdf", TestFiles.pdf());
    assertThat(Files.getPosixFilePermissions(upload.tempFile()))
        .as("暂存的临时文件")
        .isEqualTo(PosixFilePermissions.fromString("rw-r-----"));

    String relative = storage.promote(upload, 7);

    Path stored = root.resolve(relative);
    assertThat(Files.getPosixFilePermissions(stored))
        .isEqualTo(PosixFilePermissions.fromString("rw-r-----"));
    assertThat(Files.getPosixFilePermissions(stored.getParent()))
        .as("知识库目录")
        .isEqualTo(PosixFilePermissions.fromString("rwxr-x---"));
  }

  @Test
  void anExistingDirectoryKeepsItsPermissions() throws Exception {
    Path existing = root.resolve("7");
    Files.createDirectories(existing);
    Files.setPosixFilePermissions(existing, PosixFilePermissions.fromString("rwxrwxr-x"));

    inspect("a.pdf", TestFiles.pdf());

    assertThat(Files.getPosixFilePermissions(existing))
        .isEqualTo(PosixFilePermissions.fromString("rwxrwxr-x"));
  }

  @Test
  void promoteMovesTheTempFileToAGeneratedNameWithoutAnyUserText() throws Exception {
    UploadStorage.Inspected upload = inspect("../../Evil Name; rm -rf.PDF", TestFiles.pdf());

    String relative = storage.promote(upload, 7);

    assertThat(relative).matches("7/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.pdf");
    assertThat(Files.readAllBytes(root.resolve(relative))).isEqualTo(TestFiles.pdf());
    assertThat(Files.exists(upload.tempFile())).isFalse();
    assertThat(filesLeft()).isEqualTo(1);
  }

  @Test
  void deleteTempAndDeleteRemoveFilesAndTolerateMissingOnes() throws Exception {
    UploadStorage.Inspected upload = inspect("a.pdf", TestFiles.pdf());
    storage.deleteTemp(upload);
    storage.deleteTemp(upload); // 重复调用无害
    assertThat(filesLeft()).isZero();

    String relative = storage.promote(inspect("b.pdf", TestFiles.pdf()), 7);
    storage.delete(relative);
    storage.delete(relative);
    storage.delete("7/never-existed.pdf");
    assertThat(filesLeft()).isZero();
  }

  @Test
  void deleteRefusesToTouchAnythingOutsideTheUploadDirectory() throws Exception {
    Path outside = Files.createTempFile("outside-", ".txt");
    try {
      Path relative = root.toAbsolutePath().relativize(outside.toAbsolutePath());
      storage.delete(relative.toString());
      storage.delete("../" + outside.getFileName());
      assertThat(Files.exists(outside)).isTrue();
    } finally {
      Files.deleteIfExists(outside);
    }
  }

  @Test
  void aRejectedUploadLeavesNothingBehindEvenInTheKnowledgeBaseDirectory() throws Exception {
    assertRejected("a.pdf", "not a pdf".getBytes(), ErrorCode.UNSUPPORTED_FILE_TYPE);
    try (Stream<Path> files = Files.list(root.resolve("7"))) {
      assertThat(files.toList()).isEmpty();
    }
  }

  @Test
  void theNameAndTypeAreCheckedBeforeAnyFileIsWritten() throws Exception {
    assertRejected("a.exe", TestFiles.pdf(), ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertThat(Files.exists(root.resolve("7"))).isFalse(); // 连知识库目录都没有创建
  }

  @Test
  void theTypesAreExactlyPdfDocxAndMd() {
    assertThat(List.copyOf(UploadStorage.TYPES)).containsExactlyInAnyOrder("pdf", "docx", "md");
  }
}
