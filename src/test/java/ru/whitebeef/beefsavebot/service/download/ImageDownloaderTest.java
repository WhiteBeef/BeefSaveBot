package ru.whitebeef.beefsavebot.service.download;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class ImageDownloaderTest {

  private static final byte[] JPEG = new byte[]{
      (byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0, 16, 74, 70, 73, 70, 0, 1
  };

  @TempDir
  private Path tempDir;
  private HttpServer server;
  private ImageDownloader downloader;

  @BeforeEach
  public void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    downloader = new ImageDownloader();
  }

  @AfterEach
  public void tearDown() {
    server.stop(0);
  }

  @Test
  public void retriesInvalidResponseAndFallsBackToNextUrl() throws Exception {
    AtomicInteger htmlRequests = new AtomicInteger();
    server.createContext("/html", exchange -> {
      htmlRequests.incrementAndGet();
      respond(exchange, 200, "<html>challenge</html>".getBytes(StandardCharsets.UTF_8));
    });
    server.createContext("/image", exchange -> respond(exchange, 200, JPEG));
    Path target = tempDir.resolve("photo.jpg");

    downloader.download(List.of(url("/html"), url("/image")), target, "https://example.com/");

    assertArrayEquals(JPEG, Files.readAllBytes(target));
    assertEquals(2, htmlRequests.get());
  }

  @Test
  public void deletesTargetWhenNoUrlReturnsImage() throws Exception {
    server.createContext("/missing", exchange -> respond(exchange, 404, new byte[0]));
    server.createContext("/html", exchange -> respond(exchange, 200,
        "<html>not an image</html>".getBytes(StandardCharsets.UTF_8)));
    Path target = tempDir.resolve("photo.jpg");

    assertThrows(IOException.class, () -> downloader.download(
        List.of(url("/missing"), url("/html")), target, "https://example.com/"));

    assertFalse(Files.exists(target));
  }

  private String url(String path) {
    return "http://127.0.0.1:" + server.getAddress().getPort() + path;
  }

  private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
    exchange.sendResponseHeaders(status, body.length);
    exchange.getResponseBody().write(body);
    exchange.close();
  }
}
