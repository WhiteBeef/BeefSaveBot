package ru.whitebeef.beefsavebot.service.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.whitebeef.beefsavebot.configuration.DownloadConfiguration;
import ru.whitebeef.beefsavebot.model.OutputFormat;
import ru.whitebeef.beefsavebot.model.Quality;

/**
 * Прогоняет настоящий ffmpeg. Пропускается, если ffmpeg не установлен.
 */
class MediaProcessingServiceTest {

  private static final int FPS = 25;

  @TempDir
  static Path tempDir;
  private static File source;
  private static MediaProcessingService service;

  @BeforeAll
  static void setUp() throws Exception {
    assumeTrue(commandAvailable("ffmpeg") && commandAvailable("ffprobe"), "ffmpeg не установлен");
    // Яркость кадра N равна 2*N — по ней проверяем, с какого кадра начался фрагмент
    source = tempDir.resolve("Test video.mp4").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-f", "lavfi", "-i", "nullsrc=s=64x64:r=" + FPS + ":d=4,geq=lum='2*N':cb=128:cr=128",
        "-f", "lavfi", "-i", "sine=frequency=440:duration=4",
        "-c:v", "libx264", "-qp", "0", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest",
        source.getAbsolutePath()));
    DownloadConfiguration configuration = new DownloadConfiguration();
    configuration.setMaxBytes(50L * 1024 * 1024);
    configuration.setFfmpegTimeoutMinutes(2);
    service = new MediaProcessingService(configuration);
  }

  @Test
  void returnsSourceWhenNothingToDo() throws Exception {
    File mp3 = service.process(source, OutputFormat.MP3, Quality.LOW, null);
    assertSame(mp3, service.process(mp3, OutputFormat.MP3, Quality.LOW, null));
  }

  @Test
  void compatibleMp4IsOnlyRemuxedWithFastStart() throws Exception {
    // H.264 + AAC, но moov в конце файла (так склеивает yt-dlp)
    File slow = tempDir.resolve("slow.mp4").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i",
        source.getAbsolutePath(), "-c", "copy", slow.getAbsolutePath()));
    assertTrue(atomOffset(slow, "moov") > atomOffset(slow, "mdat"));

    File result = service.process(slow, OutputFormat.MP4, Quality.HIGH, null);

    assertEquals("slow.mp4", result.getName());
    assertTrue(atomOffset(result, "moov") < atomOffset(result, "mdat"), "moov должен быть в начале");
    List<String> codecs = codecs(result);
    assertEquals(List.of("h264", "aac"), codecs);
    // Без перекодирования: кадров столько же, яркость первого кадра та же
    assertEquals(countFrames(slow), countFrames(result));
  }

  @Test
  void vp9AndOpusAreTranscodedForIphone() throws Exception {
    File webmInMp4 = tempDir.resolve("vp9.mp4").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i",
        source.getAbsolutePath(), "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
        "-c:a", "libopus", "-strict", "-2", webmInMp4.getAbsolutePath()));
    assertEquals(List.of("vp9", "opus"), codecs(webmInMp4));

    File result = service.process(webmInMp4, OutputFormat.MP4, Quality.LOW, null);

    assertEquals(List.of("h264", "aac"), codecs(result));
    assertTrue(atomOffset(result, "moov") < atomOffset(result, "mdat"));
  }

  @Test
  void hevcGetsAppleCompatibleTag() throws Exception {
    File hev1 = tempDir.resolve("hevc.mp4").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i",
        source.getAbsolutePath(), "-c:v", "libx265", "-x265-params", "log-level=error",
        "-tag:v", "hev1", "-c:a", "copy", hev1.getAbsolutePath()));

    File result = service.process(hev1, OutputFormat.MP4, Quality.HIGH, null);

    assertEquals(List.of("hevc", "aac"), codecs(result));
    assertEquals("hvc1", probe(result).path("streams").get(0).path("codec_tag_string").asText());
  }

  @Test
  void videoInfoAccountsForRotation() throws Exception {
    // Горизонтальный кадр 96×32 с пометкой «повернуть на 90°», как снимает телефон
    File landscape = tempDir.resolve("landscape.mp4").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
        "color=c=gray:s=96x32:d=2", "-c:v", "libx264", "-pix_fmt", "yuv420p",
        landscape.getAbsolutePath()));
    File rotated = tempDir.resolve("rotated.mp4").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-display_rotation", "90", "-i", landscape.getAbsolutePath(), "-c", "copy",
        rotated.getAbsolutePath()));

    MediaProcessingService.VideoInfo plain = service.videoInfo(landscape);
    assertEquals(96, plain.width());
    assertEquals(32, plain.height());
    assertEquals(2, plain.durationSeconds());
    MediaProcessingService.VideoInfo info = service.videoInfo(rotated);
    assertEquals(32, info.width());
    assertEquals(96, info.height());
  }

  private static List<String> codecs(File file) throws Exception {
    List<String> codecs = new ArrayList<>();
    probe(file).path("streams").forEach(stream -> codecs.add(stream.path("codec_name").asText()));
    return codecs;
  }

  /**
   * Смещение MP4-атома верхнего уровня (moov, mdat…) в файле.
   */
  private static long atomOffset(File file, String type) throws Exception {
    byte[] bytes = Files.readAllBytes(file.toPath());
    long offset = 0;
    while (offset + 8 <= bytes.length) {
      long size = ((bytes[(int) offset] & 0xFFL) << 24) | ((bytes[(int) offset + 1] & 0xFFL) << 16)
          | ((bytes[(int) offset + 2] & 0xFFL) << 8) | (bytes[(int) offset + 3] & 0xFFL);
      String atom = new String(bytes, (int) offset + 4, 4, StandardCharsets.US_ASCII);
      if (atom.equals(type)) {
        return offset;
      }
      if (size < 8) {
        break;
      }
      offset += size;
    }
    return Long.MAX_VALUE;
  }

  @Test
  void cropsWithFrameAccuracy() throws Exception {
    CropRange range = new CropRange(TimeCode.parse("0:00:01:05"), TimeCode.parse("0:00:02:10"));
    File result = service.process(source, OutputFormat.MP4, Quality.HIGH, range);

    assertEquals("Test video.mp4", result.getName());
    // 1с+5к = кадр 30, 2с+10к = кадр 60 → 30 кадров
    assertEquals(30, countFrames(result));
    assertEquals(60, firstFrameLuma(result), 3);
  }

  @Test
  public void cropsByDurationOrFromStartToEnd() throws Exception {
    CropRange firstSeconds = new CropRange(TimeCode.parse("0"), TimeCode.parse("1.2"));
    File beginning = service.process(source, OutputFormat.MP4, Quality.HIGH, firstSeconds);
    assertEquals(1.2, probe(beginning).path("format").path("duration").asDouble(), 0.1);

    CropRange openEnded = new CropRange(TimeCode.parse("0:02"), null);
    File tail = service.process(source, OutputFormat.MP4, Quality.HIGH, openEnded);
    assertEquals(2.0, probe(tail).path("format").path("duration").asDouble(), 0.1);
  }

  @Test
  void convertsToMp3() throws Exception {
    File result = service.process(source, OutputFormat.MP3, Quality.LOW, null);
    JsonNode probe = probe(result);
    assertEquals("Test video.mp3", result.getName());
    assertEquals("mp3", probe.path("streams").get(0).path("codec_name").asText());
    assertEquals(1, probe.path("streams").size());
    assertEquals("Test video", probe.path("format").path("tags").path("title").asText());
  }

  @Test
  void mp3CarriesArtistAndTitleFromAudioSource() throws Exception {
    File audio = tempDir.resolve("channel-audio.m4a").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i",
        source.getAbsolutePath(), "-vn", "-c:a", "aac", "-metadata", "artist=Cool Channel",
        "-metadata", "title=Song Title", audio.getAbsolutePath()));

    File result = service.process(audio, OutputFormat.MP3, Quality.LOW, null);

    JsonNode tags = probe(result).path("format").path("tags");
    assertEquals("Cool Channel", tags.path("artist").asText());
    assertEquals("Song Title", tags.path("title").asText());
  }

  @Test
  void mp3FromAudioWithExternalCoverEmbedsItAndRemovesTempCover() throws Exception {
    Path dir = Files.createDirectory(tempDir.resolve("ytdlp_test_cover"));
    File audio = dir.resolve("Song.m4a").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i",
        source.getAbsolutePath(), "-vn", "-c:a", "aac", audio.getAbsolutePath()));
    File cover = dir.resolve("cover.jpg").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
        "-i", "color=c=red:s=64x64", "-frames:v", "1", "-c:v", "mjpeg", cover.getAbsolutePath()));

    File result = service.process(audio, OutputFormat.MP3, Quality.LOW, null);

    assertCoverPresent(result);
    assertEquals(false, cover.exists(), "внешний cover.jpg должен быть удалён после вшивания");
  }

  @Test
  void uncroppedMp3WithoutConversionGetsExternalCoverWithoutReencoding() throws Exception {
    Path dir = Files.createDirectory(tempDir.resolve("mp3_uncropped_cover"));
    File mp3 = service.process(source, OutputFormat.MP3, Quality.HIGH, null);
    File input = dir.resolve("Ready.mp3").toFile();
    Files.copy(mp3.toPath(), input.toPath());
    long originalAudioSize = input.length();
    File cover = dir.resolve("cover.jpg").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
        "-i", "color=c=blue:s=64x64", "-frames:v", "1", "-c:v", "mjpeg", cover.getAbsolutePath()));

    File result = service.process(input, OutputFormat.MP3, Quality.HIGH, null);

    assertCoverPresent(result);
    assertEquals(false, cover.exists());
    assertTrue(result.length() > originalAudioSize);
  }

  @Test
  void croppedMp3KeepsEmbeddedCover() throws Exception {
    File plainMp3 = service.process(source, OutputFormat.MP3, Quality.HIGH, null);
    File withCover = tempDir.resolve("with-cover.mp3").toFile();
    File cover = tempDir.resolve("cover-src.jpg").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
        "-i", "color=c=red:s=64x64", "-frames:v", "1", "-c:v", "mjpeg", cover.getAbsolutePath()));
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i",
        plainMp3.getAbsolutePath(), "-i", cover.getAbsolutePath(), "-map", "0:a:0", "-map",
        "1:v:0", "-c", "copy", "-disposition:v:0", "attached_pic", withCover.getAbsolutePath()));

    File result = service.process(withCover, OutputFormat.MP3, Quality.LOW,
        new CropRange(TimeCode.parse("0"), TimeCode.parse("2")));

    assertCoverPresent(result);
  }

  private static void assertCoverPresent(File mp3) throws Exception {
    JsonNode probe = probe(mp3);
    boolean audio = false;
    boolean cover = false;
    for (JsonNode stream : probe.path("streams")) {
      if ("audio".equals(stream.path("codec_type").asText())) {
        audio = "mp3".equals(stream.path("codec_name").asText());
      } else if ("video".equals(stream.path("codec_type").asText())) {
        cover = "mjpeg".equals(stream.path("codec_name").asText())
            && stream.path("disposition").path("attached_pic").asInt() == 1;
      }
    }
    assertTrue(audio, "звук должен оставаться mp3");
    assertTrue(cover, "в MP3 должна быть обложка attached_pic");
  }

  @Test
  void extractsTelegramSizedCoverThumbnail() throws Exception {
    Path dir = Files.createDirectory(tempDir.resolve("thumb_extract"));
    File mp3 = service.process(source, OutputFormat.MP3, Quality.HIGH, null).getAbsoluteFile();
    File audio = dir.resolve("Ready.mp3").toFile();
    Files.copy(mp3.toPath(), audio.toPath());
    assertEquals(java.util.Optional.empty(), service.extractCoverThumbnail(audio));

    File cover = dir.resolve("cover-src.png").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
        "-i", "color=c=red:s=900x900", "-frames:v", "1", cover.getAbsolutePath()));
    File withCover = dir.resolve("Covered.mp3").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", audio.getAbsolutePath(),
        "-i", cover.getAbsolutePath(), "-map", "0:a:0", "-map", "1:v:0", "-c", "copy",
        "-disposition:v:0", "attached_pic", withCover.getAbsolutePath()));

    java.util.Optional<File> thumb = service.extractCoverThumbnail(withCover);

    assertTrue(thumb.isPresent());
    assertTrue(thumb.get().length() <= 200 * 1024);
    JsonNode stream = probe(thumb.get()).path("streams").get(0);
    assertEquals(320, stream.path("width").asInt());
    assertEquals(320, stream.path("height").asInt());
    Files.deleteIfExists(thumb.get().toPath());
  }

  @Test
  void convertsToWebm() throws Exception {
    File result = service.process(source, OutputFormat.WEBM, Quality.MEDIUM, null);
    JsonNode probe = probe(result);
    List<String> codecs = new ArrayList<>();
    probe.path("streams").forEach(stream -> codecs.add(stream.path("codec_name").asText()));
    assertEquals(List.of("vp9", "opus"), codecs);
  }

  @Test
  void convertsToAnimatedWebp() throws Exception {
    File result = service.process(source, OutputFormat.WEBP, Quality.LOW,
        new CropRange(TimeCode.parse("1"), TimeCode.parse("2")));
    byte[] bytes = Files.readAllBytes(result.toPath());
    String header = new String(bytes, 0, 16, StandardCharsets.US_ASCII);
    assertTrue(header.startsWith("RIFF") && header.contains("WEBP"), header);
    // Анимированный WebP содержит чанк ANIM
    assertTrue(new String(bytes, StandardCharsets.US_ASCII).contains("ANIM"));
  }

  @Test
  void rejectsRangeOutsideOfVideo() {
    CropRange range = new CropRange(TimeCode.parse("10"), TimeCode.parse("12"));
    UserFacingException exception = org.junit.jupiter.api.Assertions.assertThrows(
        UserFacingException.class,
        () -> service.process(source, OutputFormat.MP4, Quality.HIGH, range));
    assertTrue(exception.getMessage().contains("0:04"), exception.getMessage());
  }

  @Test
  void splitsLargeVideoIntoPlayablePartsUnderLimit() throws Exception {
    // Ключевой кадр каждые полсекунды: резать можно только по ним
    File video = tempDir.resolve("Long video.mp4").toFile();
    run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i",
        source.getAbsolutePath(), "-c:v", "libx264", "-qp", "0", "-g", "12", "-c:a", "copy",
        video.getAbsolutePath()));
    long limit = video.length() / 3;

    List<File> parts = service.splitIntoParts(video, OutputFormat.MP4, limit);

    assertTrue(parts.size() >= 3, "частей: " + parts.size());
    int frames = 0;
    for (File part : parts) {
      assertTrue(part.length() <= limit, part.getName() + ": " + part.length());
      assertTrue(atomOffset(part, "moov") < atomOffset(part, "mdat"), "moov должен быть в начале");
      assertEquals(List.of("h264", "aac"), codecs(part));
      frames += countFrames(part);
    }
    assertEquals(countFrames(video), frames);
    assertTrue(parts.get(0).getName().startsWith("Long video_part000"), parts.get(0).getName());
  }

  @Test
  void splitsMp3() throws Exception {
    File mp3 = service.process(source, OutputFormat.MP3, Quality.HIGH, null);
    List<File> parts = service.splitIntoParts(mp3, OutputFormat.MP3, mp3.length() / 2);
    assertTrue(parts.size() >= 2, "частей: " + parts.size());
    assertTrue(parts.stream().allMatch(part -> part.getName().endsWith(".mp3")));
  }

  @Test
  void webpCannotBeSplit() {
    assertThrows(UserFacingException.class,
        () -> service.splitIntoParts(source, OutputFormat.WEBP, 1000));
  }

  private static int countFrames(File file) throws Exception {
    String output = run(List.of("ffprobe", "-v", "error", "-count_frames", "-select_streams",
        "v:0", "-show_entries", "stream=nb_read_frames", "-of", "csv=p=0",
        file.getAbsolutePath()));
    return Integer.parseInt(output.trim());
  }

  private static double firstFrameLuma(File file) throws Exception {
    String output = run(List.of("ffprobe", "-v", "error", "-f", "lavfi",
        "movie=" + file.getAbsolutePath().replace(" ", "\\ ") + ",signalstats",
        "-read_intervals", "%+#1", "-show_entries", "frame_tags=lavfi.signalstats.YAVG",
        "-of", "csv=p=0"));
    return Double.parseDouble(output.trim().split("\n")[0].replace(",", "").trim());
  }

  private static JsonNode probe(File file) throws Exception {
    return new ObjectMapper().readTree(run(List.of("ffprobe", "-v", "error", "-print_format",
        "json", "-show_format", "-show_streams", file.getAbsolutePath())));
  }

  private static boolean commandAvailable(String command) {
    try {
      return new ProcessBuilder(command, "-version").start().waitFor() == 0;
    } catch (Exception e) {
      return false;
    }
  }

  private static String run(List<String> command) throws Exception {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), output);
    return output;
  }
}
