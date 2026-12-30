package ru.whitebeef.beefsavebot.service.download;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Скачивает обложку для MP3 и вшивает её в ID3 (attached picture). Источники перебираются по
 * порядку, пока какой-то не скачается и не сконвертируется в JPEG.
 */
@Service
@Slf4j
public class CoverArtService {

  private static final long MAX_IMAGE_BYTES = 15L * 1024 * 1024;
  private static final String COVER_FILE_NAME = "cover.jpg";

  private final HttpClient httpClient = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  /**
   * Пробует адреса по очереди и сохраняет первую удавшуюся обложку как {@code cover.jpg} в
   * {@code directory}.
   */
  public Optional<File> downloadCover(List<String> urls, Path directory) {
    if (urls == null || urls.isEmpty()) {
      return Optional.empty();
    }
    for (String url : urls) {
      if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
        continue;
      }
      try {
        Optional<File> cover = fetchAndConvert(url, directory);
        if (cover.isPresent()) {
          return cover;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return Optional.empty();
      } catch (IOException e) {
        log.debug("Обложка по адресу {} не скачалась: {}", url, e.getMessage());
      }
    }
    log.warn("Не удалось получить обложку ни по одному из {} адресов", urls.size());
    return Optional.empty();
  }

  /**
   * Скачивает первую доступную обложку из {@code urls}, вшивает её в {@code mp3} без перекодирования
   * звука и удаляет временный файл картинки.
   */
  public boolean attachCover(File mp3, List<String> urls) {
    if (urls == null || urls.isEmpty()) {
      return false;
    }
    Optional<File> cover = downloadCover(urls, mp3.getParentFile().toPath());
    if (cover.isEmpty()) {
      return false;
    }
    try {
      return embedCover(mp3, cover.get());
    } finally {
      deleteQuietly(cover.get());
    }
  }

  /**
   * Вшивает готовый JPEG в MP3 (ID3v2.3 APIC), сохраняя остальные теги и поток звука.
   */
  public boolean embedCover(File mp3, File coverJpg) {
    Path output = mp3.toPath().resolveSibling("covered_" + mp3.getName());
    List<String> command = List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-i", mp3.getAbsolutePath(), "-i", coverJpg.getAbsolutePath(),
        "-map", "0:a:0", "-map", "1:v:0", "-map_metadata", "0", "-c", "copy",
        "-id3v2_version", "3", "-write_id3v1", "1",
        "-metadata:s:v", "title=Album cover", "-metadata:s:v", "comment=Cover (front)",
        "-disposition:v:0", "attached_pic", output.toString());
    try {
      Process process = new ProcessBuilder(command).inheritIO().start();
      if (!process.waitFor(1, TimeUnit.MINUTES) || process.exitValue() != 0
          || !Files.exists(output) || Files.size(output) == 0) {
        process.destroyForcibly();
        Files.deleteIfExists(output);
        log.warn("ffmpeg не смог вшить обложку в {}", mp3.getName());
        return false;
      }
      Files.move(output, mp3.toPath(), StandardCopyOption.REPLACE_EXISTING);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      deleteQuietly(output.toFile());
      return false;
    } catch (IOException e) {
      deleteQuietly(output.toFile());
      log.warn("Не удалось вшить обложку в {}: {}", mp3.getName(), e.getMessage());
      return false;
    }
  }

  /**
   * Кандидаты обложек из метаданных yt-dlp: сначала обложки трека/альбома (квадратные и музыкальные
   * картинки), затем превью видео. Для YouTube Music и SoundCloud добавляются адреса в большем
   * разрешении.
   */
  public static List<String> thumbnailUrls(JsonNode metadata) {
    List<JsonNode> art = new ArrayList<>();
    List<JsonNode> previews = new ArrayList<>();
    JsonNode thumbnails = metadata.path("thumbnails");
    if (thumbnails.isArray()) {
      for (JsonNode node : thumbnails) {
        String url = node.path("url").asText("");
        if (url.isBlank()) {
          continue;
        }
        if (isPreviewUrl(url, node)) {
          previews.add(node);
        } else {
          art.add(node);
        }
      }
    }
    Comparator<JsonNode> bestFirst = Comparator
        .comparingInt((JsonNode n) -> n.path("preference").asInt(0))
        .thenComparingLong(n -> (long) n.path("width").asInt(0) * n.path("height").asInt(0))
        .reversed();
    art.sort(bestFirst);
    previews.sort(bestFirst);

    Set<String> urls = new LinkedHashSet<>();
    for (JsonNode node : art) {
      addWithVariants(urls, node.path("url").asText(""));
    }
    addWithVariants(urls, metadata.path("artwork_url").asText(""));
    for (JsonNode node : previews) {
      addWithVariants(urls, node.path("url").asText(""));
    }
    addWithVariants(urls, metadata.path("thumbnail").asText(""));
    return new ArrayList<>(urls);
  }

  private static boolean isPreviewUrl(String url, JsonNode node) {
    int width = node.path("width").asInt(0);
    int height = node.path("height").asInt(0);
    if (width > 0 && width == height) {
      return false;
    }
    return url.contains("i.ytimg.com/") || url.contains("i1.ytimg.com/")
        || url.contains("i9.ytimg.com/");
  }

  private static void addWithVariants(Set<String> urls, String url) {
    if (url == null || url.isBlank()) {
      return;
    }
    if (url.contains("=w") && url.contains("-h")) {
      String large = url.replaceAll("=w\\d+-h\\d+.*$", "=w1000-h1000-l90-rj");
      urls.add(large);
    }
    if (url.contains("-large.")) {
      urls.add(url.replace("-large.", "-t500x500."));
    }
    urls.add(url);
  }

  private Optional<File> fetchAndConvert(String url, Path directory)
      throws IOException, InterruptedException {
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(25))
        .GET()
        .build();
    HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
    byte[] body = response.body();
    if (response.statusCode() != 200 || body == null || body.length == 0
        || body.length > MAX_IMAGE_BYTES) {
      log.debug("Обложка {}: HTTP {} ({} байт)", url, response.statusCode(),
          body == null ? 0 : body.length);
      return Optional.empty();
    }

    String contentType = response.headers().firstValue("Content-Type").orElse("");
    String suffix = ".jpg";
    if (contentType.startsWith("image/png")) {
      suffix = ".png";
    } else if (contentType.startsWith("image/webp")) {
      suffix = ".webp";
    } else if (contentType.startsWith("image/gif")) {
      suffix = ".gif";
    }
    Path raw = Files.createTempFile(directory, "cover_raw_", suffix);
    Path target = directory.resolve(COVER_FILE_NAME);
    try {
      Files.write(raw, body);
      List<String> command = List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
          "-i", raw.toString(), "-frames:v", "1", "-c:v", "mjpeg", "-q:v", "2", target.toString());
      Process process = new ProcessBuilder(command).inheritIO().start();
      if (process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
          && Files.exists(target) && Files.size(target) > 0) {
        return Optional.of(target.toFile());
      }
      process.destroyForcibly();
      // Без рабочего конвертера отдаём JPEG как есть, не конвертируя
      if (isJpeg(body)) {
        Files.write(target, body);
        return Optional.of(target.toFile());
      }
      Files.deleteIfExists(target);
      log.debug("ffmpeg не сконвертировал обложку {} в JPEG", url);
      return Optional.empty();
    } finally {
      Files.deleteIfExists(raw);
    }
  }

  private static boolean isJpeg(byte[] body) {
    return body.length > 3 && (body[0] & 0xFF) == 0xFF && (body[1] & 0xFF) == 0xD8
        && (body[2] & 0xFF) == 0xFF;
  }

  private static void deleteQuietly(File file) {
    if (file != null) {
      try {
        Files.deleteIfExists(file.toPath());
      } catch (IOException e) {
        log.debug("Не удалось удалить временную обложку {}: {}", file.getName(), e.getMessage());
      }
    }
  }
}
