package com.implmind.server.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.implmind.server.chat.service.SseEventReader.Event;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SseEventReaderTest {

  private static final int MAX = 1024 * 1024;

  private static SseEventReader reader(String text) {
    return new SseEventReader(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), MAX);
  }

  @Test
  void readsOneEventThenTheEndOfTheStream() throws IOException {
    SseEventReader reader = reader("event: token\ndata: {\"text\":\"hi\"}\n\n");

    assertThat(reader.next()).isEqualTo(new Event("token", "{\"text\":\"hi\"}"));
    assertThat(reader.next()).isNull();
    assertThat(reader.next()).isNull();
  }

  @Test
  void readsEventsBackToBack() throws IOException {
    SseEventReader reader =
        reader("event: token\ndata: 1\n\nevent: citations\ndata: 2\n\nevent: done\ndata: 3\n\n");

    assertThat(reader.next()).isEqualTo(new Event("token", "1"));
    assertThat(reader.next()).isEqualTo(new Event("citations", "2"));
    assertThat(reader.next()).isEqualTo(new Event("done", "3"));
    assertThat(reader.next()).isNull();
  }

  @Test
  void aSingleLeadingSpaceAfterTheColonIsDropped() throws IOException {
    assertThat(reader("event:a\ndata:b\n\n").next()).isEqualTo(new Event("a", "b"));
    assertThat(reader("event: a\ndata: b\n\n").next()).isEqualTo(new Event("a", "b"));
    assertThat(reader("data:  b\n\n").next().data()).isEqualTo(" b");
  }

  @Test
  void multipleDataLinesAreJoinedWithNewlines() throws IOException {
    assertThat(reader("data: a\ndata: b\ndata:\ndata: c\n\n").next().data()).isEqualTo("a\nb\n\nc");
  }

  @Test
  void anEmptyDataLineIsAnEventWithEmptyData() throws IOException {
    assertThat(reader("event: x\ndata:\n\n").next()).isEqualTo(new Event("x", ""));
    assertThat(reader("event: x\ndata\n\n").next()).isEqualTo(new Event("x", ""));
  }

  @Test
  void commentsAndUnknownFieldsAreIgnored() throws IOException {
    SseEventReader reader =
        reader(": keep-alive\nid: 7\nretry: 1000\nfoo: bar\nevent: token\n: another\ndata: x\n\n");

    assertThat(reader.next()).isEqualTo(new Event("token", "x"));
  }

  @Test
  void anEventWithoutANameIsCalledMessage() throws IOException {
    assertThat(reader("data: x\n\n").next()).isEqualTo(new Event("message", "x"));
  }

  @Test
  void crlfLineEndingsWork() throws IOException {
    SseEventReader reader = reader("event: token\r\ndata: x\r\n\r\nevent: done\r\ndata: y\r\n\r\n");

    assertThat(reader.next()).isEqualTo(new Event("token", "x"));
    assertThat(reader.next()).isEqualTo(new Event("done", "y"));
  }

  @Test
  void anEventWithoutDataIsSkippedAndItsNameDoesNotLeakIntoTheNext() throws IOException {
    SseEventReader reader = reader("event: ghost\n\ndata: real\n\n");

    assertThat(reader.next()).isEqualTo(new Event("message", "real"));
    assertThat(reader.next()).isNull();
  }

  @Test
  void blankLinesBetweenEventsAreHarmless() throws IOException {
    SseEventReader reader = reader("\n\ndata: a\n\n\n\ndata: b\n\n");

    assertThat(reader.next().data()).isEqualTo("a");
    assertThat(reader.next().data()).isEqualTo("b");
  }

  @Test
  void anEventThatIsNotTerminatedByABlankLineIsDropped() throws IOException {
    assertThat(reader("event: token\ndata: x\n").next()).isNull();
    assertThat(reader("event: token\ndata: x").next()).isNull();
    assertThat(reader("").next()).isNull();

    SseEventReader reader = reader("data: complete\n\ndata: cut off");
    assertThat(reader.next().data()).isEqualTo("complete");
    assertThat(reader.next()).isNull();
  }

  @Test
  void aByteOrderMarkAtTheStartIsIgnored() throws IOException {
    assertThat(reader("\uFEFFevent: token\ndata: x\n\n").next()).isEqualTo(new Event("token", "x"));
  }

  @Test
  void aByteOrderMarkInTheMiddleOfTheStreamIsNotStripped() throws IOException {
    // 只有流开头的 BOM 才被忽略；后面出现的是内容，这一行的字段名因此是未知字段，整个事件没有 data
    SseEventReader reader = reader("data: a\n\n\uFEFFdata: b\n\n");

    assertThat(reader.next().data()).isEqualTo("a");
    assertThat(reader.next()).isNull();
  }

  @Test
  void multiByteCharactersSurviveBytewiseDelivery() throws IOException {
    String text = "event: token\ndata: {\"text\":\"中文😀结束\"}\n\n";
    InputStream oneByteAtATime =
        new InputStream() {
          private final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
          private int index;

          @Override
          public int read() {
            return index < bytes.length ? bytes[index++] & 0xff : -1;
          }

          @Override
          public int read(byte[] b, int off, int len) {
            int value = read();
            if (value < 0) {
              return -1;
            }
            b[off] = (byte) value;
            return 1;
          }
        };

    Event event = new SseEventReader(oneByteAtATime, MAX).next();

    assertThat(event.data()).isEqualTo("{\"text\":\"中文😀结束\"}");
  }

  @Test
  void eventsLargerThanTheInternalBufferWork() throws IOException {
    String big = "中".repeat(20_000); // 60000 字节，远超 8192 的读取缓冲，且字符会跨越缓冲边界
    SseEventReader reader = reader("event: citations\ndata: " + big + "\n\ndata: next\n\n");

    assertThat(reader.next().data()).isEqualTo(big);
    assertThat(reader.next().data()).isEqualTo("next");
  }

  @Test
  void theSizeLimitCountsLineContentAcrossTheWholeEvent() throws IOException {
    // "data: " 占 6 个字节，所以 data 行内容为 max - 6 个 a 时，事件正好是上限
    int max = 100;
    String atLimit = "data: " + "a".repeat(max - 6) + "\n\n";
    String overByOne = "data: " + "a".repeat(max - 5) + "\n\n";

    assertThat(new SseEventReader(stream(atLimit), max).next().data()).hasSize(max - 6);
    assertThatThrownBy(() -> new SseEventReader(stream(overByOne), max).next())
        .isInstanceOf(IOException.class);

    // 拆成很多短行也一样：上限是整个事件，不是单行
    String manyLines = ("data: " + "a".repeat(44) + "\n").repeat(3) + "\n"; // 3 × 50 = 150 > 100
    assertThatThrownBy(() -> new SseEventReader(stream(manyLines), max).next())
        .isInstanceOf(IOException.class);
  }

  @Test
  void aLineWithoutAnEndingCannotExhaustMemory() {
    String endless = "data: " + "a".repeat(5000);
    assertThatThrownBy(() -> new SseEventReader(stream(endless), 1000).next())
        .isInstanceOf(IOException.class);
  }

  @Test
  void theLimitStartsOverForEachEvent() throws IOException {
    int max = 100;
    String twoEvents = ("data: " + "a".repeat(94) + "\n\n").repeat(2);
    SseEventReader reader = new SseEventReader(stream(twoEvents), max);

    assertThat(reader.next().data()).hasSize(94);
    assertThat(reader.next().data()).hasSize(94);
  }

  @Test
  void readFailuresPropagate() {
    InputStream failing =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("连接被重置");
          }
        };

    assertThatThrownBy(() -> new SseEventReader(failing, MAX).next())
        .isInstanceOf(IOException.class)
        .hasMessage("连接被重置");
  }

  private static InputStream stream(String text) {
    return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
  }
}
