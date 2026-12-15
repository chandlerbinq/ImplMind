package com.implmind.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 测试用的文件内容：刚好能通过（或刚好通不过）上传时的文件头校验。 */
public final class TestFiles {

  private TestFiles() {}

  public static byte[] zip(String... entryNames) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      for (String name : entryNames) {
        zip.putNextEntry(new ZipEntry(name));
        zip.write('x');
        zip.closeEntry();
      }
    }
    return out.toByteArray();
  }

  /** 有 Word 文档必需的两个部分的 ZIP。 */
  public static byte[] docx() throws IOException {
    return zip("[Content_Types].xml", "word/document.xml", "word/styles.xml");
  }

  public static byte[] pdf() {
    return "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
  }
}
