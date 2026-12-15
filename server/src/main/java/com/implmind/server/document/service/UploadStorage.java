package com.implmind.server.document.service;

import com.implmind.server.common.exception.BusinessException;
import com.implmind.server.common.exception.ErrorCode;
import com.implmind.server.document.UploadProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 上传文件的校验和落盘（ARCHITECTURE.md 7.1，规则和理由见 ADR 0012）。
 *
 * <p>先流式写入临时文件，边写边算哈希、数字节；校验通过才改名为正式文件名。存储路径只由知识库 id、随机 UUID 和白名单里的 扩展名组成，不含用户提供的任何字符。
 */
@Component
public class UploadStorage {

  private static final Logger log = LoggerFactory.getLogger(UploadStorage.class);

  static final Set<String> TYPES = Set.of("pdf", "docx", "md");
  private static final int MAX_NAME_CHARS = 255;
  private static final int MAX_ZIP_ENTRIES = 10_000;
  private static final byte[] PDF_MAGIC = "%PDF-".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] ZIP_MAGIC = {'P', 'K', 3, 4};

  /**
   * 目录 {@code rwxr-x---}、文件 {@code rw-r-----}（docs/adr/0016 I4）。{@code Files.createTempFile} 默认是
   * {@code rw-------}，改名后保留：Java 和 Python 是同一个用户时没事，M3 里 ai 容器如果是另一个用户， 读文件会得到权限错误，现象是"重试 3
   * 次后失败"，看上去像共享卷故障。约定：两个容器以同一个组运行。 不是 POSIX 文件系统（开发机上的 Windows）时不设置。
   */
  private static final FileAttribute<?>[] DIRECTORY_PERMISSIONS = posixAttribute("rwxr-x---");

  private static final FileAttribute<?>[] FILE_PERMISSIONS = posixAttribute("rw-r-----");

  private static FileAttribute<?>[] posixAttribute(String permissions) {
    if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      return new FileAttribute<?>[0];
    }
    return new FileAttribute<?>[] {
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))
    };
  }

  private final UploadProperties props;

  public UploadStorage(UploadProperties props) {
    this.props = props;
  }

  /** 通过校验、暂存在临时文件里的上传。 */
  public record Inspected(String fileName, String type, long size, String sha256, Path tempFile) {}

  public Inspected inspect(String originalName, InputStream in, long kbId) throws IOException {
    String fileName = sanitizeName(originalName);
    String type = typeOf(fileName);

    Path dir = kbDir(kbId);
    Files.createDirectories(dir, DIRECTORY_PERMISSIONS);
    Path temp = Files.createTempFile(dir, ".upload-", ".tmp", FILE_PERMISSIONS);
    boolean ok = false;
    try {
      MessageDigest digest = newDigest();
      long size = copy(in, temp, digest);
      if (size == 0) {
        throw new BusinessException(ErrorCode.VALIDATION_FAILED, "文件不能为空");
      }
      if (!contentMatches(type, temp)) {
        throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
      }
      ok = true;
      return new Inspected(fileName, type, size, HexFormat.of().formatHex(digest.digest()), temp);
    } finally {
      if (!ok) {
        deleteQuietly(temp);
      }
    }
  }

  /** 把临时文件改名为正式文件，返回相对于上传目录的路径（写进 {@code document.storage_path}）。 */
  public String promote(Inspected upload, long kbId) throws IOException {
    String relative = kbId + "/" + UUID.randomUUID() + "." + upload.type();
    Files.move(upload.tempFile(), props.dir().resolve(relative), StandardCopyOption.ATOMIC_MOVE);
    return relative;
  }

  public void deleteTemp(Inspected upload) {
    deleteQuietly(upload.tempFile());
  }

  /** 删除已落盘的文件。失败只记日志：磁盘上多一个文件不影响业务。 */
  public void delete(String storagePath) {
    Path file = props.dir().resolve(storagePath).normalize();
    if (!file.startsWith(props.dir().normalize())) {
      log.error("拒绝删除上传目录之外的路径");
      return;
    }
    deleteQuietly(file);
  }

  // ------------------------------------------------------------------ 文件名

  /** 去掉路径、控制字符和不可见的方向控制字符；只用于显示，不参与存储路径。 */
  static String sanitizeName(String original) {
    String name = original == null ? "" : original;
    name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
    StringBuilder cleaned = new StringBuilder();
    name.codePoints()
        .filter(cp -> !Character.isISOControl(cp) && Character.getType(cp) != Character.FORMAT)
        .forEach(cleaned::appendCodePoint);
    String result = cleaned.toString().strip();
    if (result.isEmpty()) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "文件名不能为空");
    }
    if (result.codePointCount(0, result.length()) > MAX_NAME_CHARS) {
      throw new BusinessException(ErrorCode.VALIDATION_FAILED, "文件名过长");
    }
    return result;
  }

  static String typeOf(String fileName) {
    int dot = fileName.lastIndexOf('.');
    String ext = dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    if (!TYPES.contains(ext)) {
      throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
    }
    return ext;
  }

  // ------------------------------------------------------------------ 内容

  private long copy(InputStream in, Path target, MessageDigest digest) throws IOException {
    long limit = props.maxBytes();
    long total = 0;
    byte[] buffer = new byte[64 * 1024];
    try (var out = Files.newOutputStream(target)) {
      int n;
      while ((n = in.read(buffer)) != -1) {
        total += n;
        if (total > limit) {
          // 不依赖请求头里的长度：边写边数，超过就中止
          throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
        }
        digest.update(buffer, 0, n);
        out.write(buffer, 0, n);
      }
    }
    return total;
  }

  static boolean contentMatches(String type, Path file) throws IOException {
    return switch (type) {
      case "pdf" -> startsWith(file, PDF_MAGIC);
      case "docx" -> startsWith(file, ZIP_MAGIC) && looksLikeDocx(file);
      case "md" -> isUtf8Text(file);
      default -> false;
    };
  }

  private static boolean startsWith(Path file, byte[] magic) throws IOException {
    try (InputStream in = Files.newInputStream(file)) {
      return java.util.Arrays.equals(in.readNBytes(magic.length), magic);
    }
  }

  /** 只读 ZIP 的目录，不解压：压缩炸弹碰不到我们。 */
  private static boolean looksLikeDocx(Path file) {
    try (ZipFile zip = new ZipFile(file.toFile())) {
      if (zip.size() > MAX_ZIP_ENTRIES) {
        return false;
      }
      return zip.getEntry("[Content_Types].xml") != null
          && zip.getEntry("word/document.xml") != null;
    } catch (IOException e) {
      return false; // 不是合法的 ZIP
    }
  }

  private static boolean isUtf8Text(Path file) throws IOException {
    CharsetDecoder decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    try (Reader reader = new InputStreamReader(Files.newInputStream(file), decoder)) {
      char[] buffer = new char[8192];
      int n;
      while ((n = reader.read(buffer)) != -1) {
        for (int i = 0; i < n; i++) {
          if (buffer[i] == '\0') {
            return false; // 文本里不会有 NUL，有就是二进制文件
          }
        }
      }
      return true;
    } catch (java.nio.charset.CharacterCodingException e) {
      return false;
    }
  }

  private Path kbDir(long kbId) {
    return props.dir().resolve(Long.toString(kbId));
  }

  private static MessageDigest newDigest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JDK 必须支持 SHA-256", e);
    }
  }

  private static void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      log.warn("删除文件失败：{}", e.getClass().getSimpleName());
    }
  }
}
