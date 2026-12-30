package ru.whitebeef.beefsavebot.service.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoverArtServiceTest {

  private static final String RED_JPEG_BASE64 =
      "/9j/4AAQSkZJRgABAgAAAQABAAD//gAQTGF2YzYwLjMxLjEwMgD/2wBDAAgEBAQEBAUFBQUFBQYGBgYGBgYGBgYGBgYHBwcICAgHBwcGBgcHCAgICAkJCQgICAgJCQoKCgwMCwsODg4RERT/xABMAAEBAAAAAAAAAAAAAAAAAAAABgEBAQAAAAAAAAAAAAAAAAAABgcQAQAAAAAAAAAAAAAAAAAAAAARAQAAAAAAAAAAAAAAAAAAAAD/wAARCAAQABADASIAAhEAAxEA/9oADAMBAAIRAxEAPwCLAFF/f//Z";

  @TempDir
  Path tempDir;

  @Test
  void thumbnailUrlsPutArtBeforePreviewAndAddLargeVariants() throws Exception {
    String json = """
        {
          "thumbnails": [
            {"url": "https://i.ytimg.com/vi/id/maxresdefault.jpg", "width": 1280, "height": 720, "preference": 99},
            {"url": "https://lh3.googleusercontent.com/abc=w60-h60", "width": 60, "height": 60, "preference": 1},
            {"url": "https://i.ytimg.com/vi/id/hqdefault.jpg", "width": 480, "height": 360, "preference": 10}
          ],
          "thumbnail": "https://i.ytimg.com/vi/id/hqdefault.jpg"
        }""";
    List<String> urls = CoverArtService.thumbnailUrls(new ObjectMapper().readTree(json));

    assertEquals("https://lh3.googleusercontent.com/abc=w1000-h1000-l90-rj", urls.get(0));
    assertEquals("https://lh3.googleusercontent.com/abc=w60-h60", urls.get(1));
    assertTrue(urls.indexOf("https://i.ytimg.com/vi/id/maxresdefault.jpg")
        > urls.indexOf("https://lh3.googleusercontent.com/abc=w60-h60"));

    String scJson = """
        {"thumbnails": [{"url": "https://i1.sndcdn.com/artworks-123-large.jpg", "width": 100, "height": 100}]}""";
    List<String> scUrls = CoverArtService.thumbnailUrls(new ObjectMapper().readTree(scJson));
    assertEquals(List.of("https://i1.sndcdn.com/artworks-123-t500x500.jpg",
        "https://i1.sndcdn.com/artworks-123-large.jpg"), scUrls);
  }

  @Test
  void yandexCoverVariantsExpandPlaceholderSizes() {
    List<String> variants = YandexMusicDownloadService.coverUriVariants(
        "//avatars.yandex.net/get-music-content/123/%%");
    assertEquals(List.of(
        "https://avatars.yandex.net/get-music-content/123/1000x1000",
        "https://avatars.yandex.net/get-music-content/123/600x600",
        "https://avatars.yandex.net/get-music-content/123/400x400"), variants);
    assertEquals(List.of("https://avatars.yandex.net/a/b"),
        YandexMusicDownloadService.coverUriVariants("avatars.yandex.net/a/b"));
    assertTrue(YandexMusicDownloadService.coverUriVariants(" ").isEmpty());
  }

  @Test
  void downloadCoverTriesNextAddressUntilOneWorks() throws Exception {
    byte[] jpeg = Base64.getDecoder().decode(RED_JPEG_BASE64);
    AtomicInteger okHits = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/404", exchange -> {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
    });
    server.createContext("/broken", exchange -> {
      byte[] bytes = "not an image".getBytes();
      exchange.getResponseHeaders().add("Content-Type", "text/plain");
      exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.createContext("/ok", exchange -> {
      okHits.incrementAndGet();
      exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
      exchange.sendResponseHeaders(200, jpeg.length);
      exchange.getResponseBody().write(jpeg);
      exchange.close();
    });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      CoverArtService service = new CoverArtService();

      Optional<File> cover = service.downloadCover(
          List.of(base + "/404", base + "/broken", base + "/ok"), tempDir);

      assertTrue(cover.isPresent());
      assertEquals("cover.jpg", cover.get().getName());
      assertEquals(jpeg.length, cover.get().length());
      assertEquals(1, okHits.get());
      try (Stream<Path> files = Files.list(tempDir)) {
        assertEquals(1, files.count(), "не должно оставаться сырых временных картинок");
      }
      assertFalse(service.downloadCover(List.of(base + "/404"), tempDir).isPresent());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void attachCoverEmbedsJpgIntoMp3AndCleansUp() throws Exception {
    assumeTrue(commandAvailable("ffmpeg"), "ffmpeg не установлен");
    File mp3 = tempDir.resolve("song.mp3").toFile();
    assertEquals(0, new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-f", "lavfi", "-i", "sine=duration=1", "-c:a", "libmp3lame", "-metadata", "artist=Band",
        "-metadata", "title=Song", mp3.getAbsolutePath()).inheritIO().start().waitFor());

    Path jpg = tempDir.resolve("source.jpg");
    assertEquals(0, new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-f", "lavfi", "-i", "color=c=blue:s=64x64", "-frames:v", "1", "-c:v", "mjpeg",
        jpg.toString()).inheritIO().start().waitFor());
    byte[] jpgBytes = Files.readAllBytes(jpg);
    Files.deleteIfExists(jpg);

    HttpServer coverServer = HttpServer.create(
        new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    coverServer.createContext("/cover.jpg", exchange -> {
      exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
      exchange.sendResponseHeaders(200, jpgBytes.length);
      exchange.getResponseBody().write(jpgBytes);
      exchange.close();
    });
    coverServer.start();
    try {
      String base = "http://127.0.0.1:" + coverServer.getAddress().getPort();
      CoverArtService service = new CoverArtService();
      assertTrue(service.attachCover(mp3, List.of(base + "/404", base + "/cover.jpg")));
    } finally {
      coverServer.stop(0);
    }

    try (var files = Files.list(tempDir)) {
      assertEquals(List.of("song.mp3"),
          files.map(path -> path.getFileName().toString()).sorted().toList());
    }
    String probe = new String(new ProcessBuilder("ffprobe", "-v", "error", "-print_format", "json",
        "-show_format", "-show_streams", mp3.getAbsolutePath()).start().getInputStream()
        .readAllBytes());
    assertTrue(probe.contains("\"attached_pic\": 1"), probe);
    assertTrue(probe.contains("Song"), probe);
    assertTrue(probe.contains("Band"), probe);
  }

  private static boolean commandAvailable(String command) {
    try {
      return new ProcessBuilder(command, "-version").start().waitFor() == 0;
    } catch (Exception e) {
      return false;
    }
  }
}
