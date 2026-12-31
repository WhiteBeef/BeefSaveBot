package ru.whitebeef.beefsavebot.service.download;

import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class ImageDownloader {

  private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
      + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
  private static final int ATTEMPTS_PER_URL = 2;
  private static final int HEADER_SIZE = 12;
  private static final Set<String> ISO_IMAGE_BRANDS = Set.of("avif", "avis", "heic", "heix",
      "hevc", "hevx", "mif1", "msf1");

  private final HttpClient httpClient = HttpClient.newBuilder()
      .followRedirects(HttpClient.Redirect.NORMAL)
      .cookieHandler(new CookieManager())
      .connectTimeout(Duration.ofSeconds(15))
      .build();

  public void download(List<String> urls, Path target, String referer)
      throws IOException, InterruptedException {
    IOException lastError = new IOException("Нет ссылок на картинку");
    for (String url : new LinkedHashSet<>(urls)) {
      for (int attempt = 0; attempt < ATTEMPTS_PER_URL; attempt++) {
        try {
          downloadOnce(url, target, referer);
          return;
        } catch (IOException e) {
          lastError = e;
          Files.deleteIfExists(target);
        } catch (InterruptedException e) {
          Files.deleteIfExists(target);
          throw e;
        }
      }
    }
    throw lastError;
  }

  private void downloadOnce(String url, Path target, String referer)
      throws IOException, InterruptedException {
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(30))
        .header("User-Agent", USER_AGENT)
        .header("Accept-Language", "en-US,en;q=0.9")
        .header("Referer", referer)
        .GET()
        .build();
    HttpResponse<Path> response = httpClient.send(request, HttpResponse.BodyHandlers.ofFile(target));
    if (response.statusCode() != 200) {
      throw new IOException("HTTP " + response.statusCode() + " при скачивании картинки");
    }
    if (!hasImageSignature(target)) {
      throw new IOException("Сервер вернул не картинку");
    }
  }

  private static boolean hasImageSignature(Path file) throws IOException {
    if (!Files.isRegularFile(file) || Files.size(file) < HEADER_SIZE) {
      return false;
    }
    byte[] header = new byte[HEADER_SIZE];
    try (InputStream in = Files.newInputStream(file)) {
      int read = in.readNBytes(header, 0, header.length);
      if (read != header.length) {
        return false;
      }
    }
    if ((header[0] & 0xff) == 0xff && (header[1] & 0xff) == 0xd8
        && (header[2] & 0xff) == 0xff) {
      return true;
    }
    if (matches(header, 0, "\u0089PNG\r\n\u001a\n") || matches(header, 0, "GIF87a")
        || matches(header, 0, "GIF89a")) {
      return true;
    }
    if (matches(header, 0, "RIFF") && matches(header, 8, "WEBP")) {
      return true;
    }
    return matches(header, 4, "ftyp") && ISO_IMAGE_BRANDS.contains(
        new String(header, 8, 4, StandardCharsets.US_ASCII));
  }

  private static boolean matches(byte[] data, int offset, String marker) {
    byte[] expected = marker.getBytes(StandardCharsets.ISO_8859_1);
    if (offset + expected.length > data.length) {
      return false;
    }
    for (int i = 0; i < expected.length; i++) {
      if (data[offset + i] != expected[i]) {
        return false;
      }
    }
    return true;
  }
}
