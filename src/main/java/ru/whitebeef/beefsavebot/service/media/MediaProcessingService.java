package ru.whitebeef.beefsavebot.service.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.whitebeef.beefsavebot.configuration.DownloadConfiguration;
import ru.whitebeef.beefsavebot.model.OutputFormat;
import ru.whitebeef.beefsavebot.model.Quality;
import ru.whitebeef.beefsavebot.service.download.YtDlpClient;

/**
 * Конвертация и обрезка медиафайлов через ffmpeg.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MediaProcessingService {

  private static final int MIN_AUDIO_KBPS = 32;

  private final DownloadConfiguration downloadConfiguration;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Приводит файл к нужному формату и, если задан диапазон, обрезает его.
   *
   * @return исходный файл, если обработка не нужна, иначе новый файл в отдельной временной
   * директории
   */
  public File process(File input, OutputFormat format, Quality quality, CropRange crop)
      throws IOException, InterruptedException {
    File externalCover = format == OutputFormat.MP3 ? externalCoverOf(input) : null;
    if (crop == null && extensionOf(input).equals(format.getExtension())) {
      if (format != OutputFormat.MP3) {
        return format == OutputFormat.MP4 ? ensureIosCompatible(input, quality) : input;
      }
      if (externalCover != null) {
        if (probe(input).hasCover()) {
          deleteQuietly(externalCover);
          return input;
        }
        return mp3WithExternalCover(input, externalCover);
      }
      return input;
    }
    MediaInfo info = probe(input);
    Double start = null;
    Double duration = null;
    if (crop != null) {
      double from = crop.start().toSeconds(info.fps());
      Double to = crop.end() == null ? info.duration() : crop.end().toSeconds(info.fps());
      if (to != null && to <= from) {
        throw new UserFacingException("Конец фрагмента должен быть позже начала");
      }
      if (info.duration() != null && from >= info.duration()) {
        throw new UserFacingException("Начало фрагмента дальше конца видео (длительность "
            + formatSeconds(info.duration()) + ")");
      }
      if (to != null && info.duration() != null) {
        to = Math.min(to, info.duration());
      }
      // Сдвиг на полкадра назад: кадр, начинающийся ровно в таймкоде, гарантированно попадёт в
      // фрагмент, а предыдущий — нет
      double shift = info.fps() != null && info.fps() > 0 ? 0.5 / info.fps() : 0;
      start = Math.max(0, from - shift);
      duration = to == null ? null : to - from;
    }
    double resultDuration = duration != null ? duration
        : info.duration() != null ? info.duration() : -1;

    String baseName = baseNameOf(input);
    Path outputDir = Files.createTempDirectory("media_");
    File output = outputDir.resolve(baseName + "." + format.getExtension()).toFile();

    List<String> command = new ArrayList<>(List.of("ffmpeg", "-hide_banner", "-loglevel", "error",
        "-y"));
    if (start != null) {
      // -ss перед -i при перекодировании даёт точную (до кадра) позицию
      command.add("-ss");
      command.add(formatNumber(start));
    }
    command.add("-i");
    command.add(input.getAbsolutePath());
    File coverForConversion = format == OutputFormat.MP3 && !info.hasCover()
        ? externalCover : null;
    if (coverForConversion != null) {
      command.add("-i");
      command.add(coverForConversion.getAbsolutePath());
    }
    if (duration != null) {
      command.add("-t");
      command.add(formatNumber(duration));
    }
    command.addAll(encoderArgs(format, quality, info, resultDuration, baseName,
        coverForConversion != null));
    command.add(output.getAbsolutePath());

    log.info("Запуск ffmpeg: {}", String.join(" ", command));
    try {
      run(command, outputDir);
    } finally {
      deleteQuietly(externalCover);
    }
    if (!output.exists() || output.length() == 0) {
      YtDlpClient.deleteDirectory(outputDir);
      throw new RuntimeException("ffmpeg не создал выходной файл");
    }
    return output;
  }

  private List<String> encoderArgs(OutputFormat format, Quality quality, MediaInfo info,
      double durationSeconds, String title, boolean externalCover) {
    List<String> args = new ArrayList<>();
    switch (format) {
      case MP4 -> {
        if (!info.hasVideo()) {
          throw new UserFacingException("В исходнике нет видео — выберите формат MP3");
        }
        args.addAll(List.of("-map", "0:v:0", "-map", "0:a:0?",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", String.valueOf(quality.getX264Crf()),
            "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "160k",
            "-movflags", "+faststart"));
      }
      case WEBM -> {
        if (!info.hasVideo()) {
          throw new UserFacingException("В исходнике нет видео — выберите формат MP3");
        }
        args.addAll(List.of("-map", "0:v:0", "-map", "0:a:0?",
            "-c:v", "libvpx-vp9", "-b:v", "0", "-crf", String.valueOf(quality.getVp9Crf()),
            "-deadline", "realtime", "-cpu-used", "8", "-row-mt", "1",
            "-c:a", "libopus", "-b:a", "128k"));
      }
      case WEBP -> {
        if (!info.hasVideo()) {
          throw new UserFacingException("В исходнике нет видео — выберите формат MP3");
        }
        args.addAll(List.of("-map", "0:v:0", "-an",
            "-vf", "fps=" + quality.getWebpFps()
                + ",scale='min(" + quality.getWebpWidth() + ",iw)':-2:flags=lanczos",
            "-c:v", "libwebp", "-lossless", "0", "-q:v", String.valueOf(quality.getWebpQuality()),
            "-compression_level", "4", "-loop", "0"));
      }
      case MP3 -> {
        if (!info.hasAudio()) {
          throw new UserFacingException("В этом видео нет звука");
        }
        args.addAll(List.of("-map", "0:a:0",
            "-c:a", "libmp3lame", "-b:a", audioBitrate(quality, durationSeconds) + "k",
            "-id3v2_version", "3"));
        if (externalCover) {
          args.addAll(List.of("-map", "1:v:0", "-c:v:0", "copy", "-disposition:v:0", "attached_pic",
              "-metadata:s:v", "title=Album cover", "-metadata:s:v", "comment=Cover (front)"));
        } else if (info.hasCover()) {
          // Исходник уже содержит обложку — переносим её без перекодирования
          args.addAll(List.of("-map", "0:v:0", "-c:v:0", "copy", "-disposition:v:0", "attached_pic"));
        }
        // Из видео метаданные трека не переносятся, подписываем файл его названием
        String mp3Title = info.hasVideo() || info.titleTag() == null ? title : info.titleTag();
        args.addAll(List.of("-metadata", "title=" + mp3Title));
        if (info.artistTag() != null) {
          args.addAll(List.of("-metadata", "artist=" + info.artistTag()));
        }
      }
    }
    return args;
  }

  /**
   * Битрейт выбранного качества, но не больше, чем позволяет уложиться в лимит размера.
   */
  private int audioBitrate(Quality quality, double durationSeconds) {
    int kbps = quality.getAudioKbps();
    if (durationSeconds > 0) {
      long fitting = (long) (downloadConfiguration.getMaxBytes() * 8 * 0.95
          / durationSeconds / 1000);
      kbps = (int) Math.max(MIN_AUDIO_KBPS, Math.min(kbps, fitting));
    }
    return kbps;
  }

  /**
   * Готовит MP4 к просмотру на iPhone. Совместимые кодеки (H.264 8 бит или HEVC плюс AAC/MP3)
   * только перепаковываются: moov переносится в начало файла (иначе iOS не начинает играть до
   * полной загрузки), у HEVC ставится тег hvc1 (с hev1 плееры Apple его не открывают).
   * Остальное (VP9, AV1, Opus, 10-битный H.264…) перекодируется в H.264/AAC.
   */
  File ensureIosCompatible(File input, Quality quality) throws IOException, InterruptedException {
    MediaInfo info = probe(input);
    if (!info.hasVideo()) {
      return input;
    }
    boolean hevc = "hevc".equals(info.videoCodec());
    boolean videoOk = ("h264".equals(info.videoCodec())
        && ("yuv420p".equals(info.pixFmt()) || "yuvj420p".equals(info.pixFmt())))
        || (hevc && info.pixFmt() != null && info.pixFmt().startsWith("yuv420p"));
    boolean audioOk = !info.hasAudio() || "aac".equals(info.audioCodec())
        || "mp3".equals(info.audioCodec());

    Path outputDir = Files.createTempDirectory("media_");
    File output = outputDir.resolve(baseNameOf(input) + ".mp4").toFile();
    List<String> command = new ArrayList<>(List.of("ffmpeg", "-hide_banner", "-loglevel", "error",
        "-y", "-i", input.getAbsolutePath(), "-map", "0:v:0", "-map", "0:a:0?"));
    if (videoOk) {
      command.addAll(List.of("-c:v", "copy"));
      if (hevc) {
        command.addAll(List.of("-tag:v", "hvc1"));
      }
    } else {
      log.info("Перекодирую видео {} ({}, {}) в H.264 для совместимости с iPhone",
          input.getName(), info.videoCodec(), info.pixFmt());
      command.addAll(List.of("-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2", "-c:v", "libx264",
          "-preset", "veryfast", "-crf", String.valueOf(quality.getX264Crf()),
          "-pix_fmt", "yuv420p"));
    }
    if (audioOk) {
      command.addAll(List.of("-c:a", "copy"));
    } else {
      log.info("Перекодирую звук {} ({}) в AAC", input.getName(), info.audioCodec());
      command.addAll(List.of("-c:a", "aac", "-b:a", "160k"));
    }
    command.addAll(List.of("-movflags", "+faststart", output.getAbsolutePath()));
    run(command, outputDir);
    if (!output.exists() || output.length() == 0) {
      YtDlpClient.deleteDirectory(outputDir);
      throw new RuntimeException("ffmpeg не создал выходной файл");
    }
    return output;
  }

  /**
   * Размеры и длительность для отправки видео в Telegram: без них плеер на iOS может показать
   * неверные пропорции. {@code null}, если прочитать не удалось.
   */
  public VideoInfo videoInfo(File file) {
    try {
      MediaInfo info = probe(file);
      if (!info.hasVideo() || info.width() == null || info.height() == null) {
        return null;
      }
      return new VideoInfo(info.width(), info.height(),
          info.duration() == null ? null : (int) Math.round(info.duration()));
    } catch (Exception e) {
      log.debug("Не удалось прочитать параметры видео {}: {}", file.getName(), e.getMessage());
      return null;
    }
  }

  public record VideoInfo(int width, int height, Integer durationSeconds) {

  }

  /**
   * Миниатюра для поля {@code thumbnail} в Telegram (JPEG, до 320×320 и 200 КБ), извлечённая из
   * обложки MP3. Пусто, если обложки нет или извлечь не удалось. Временный файл удаляет вызывающий.
   */
  public Optional<File> extractCoverThumbnail(File mp3) {
    try {
      if (!probe(mp3).hasCover()) {
        return Optional.empty();
      }
      Path target = Files.createTempFile("audio_thumb_", ".jpg");
      List<String> command = List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
          "-i", mp3.getAbsolutePath(), "-map", "0:v:0", "-frames:v", "1",
          "-vf", "scale=320:320:force_original_aspect_ratio=decrease",
          "-c:v", "mjpeg", "-q:v", "5", target.toString());
      Process process = new ProcessBuilder(command).inheritIO().start();
      if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0
          || !Files.exists(target) || Files.size(target) == 0
          || Files.size(target) > 200 * 1024) {
        process.destroyForcibly();
        Files.deleteIfExists(target);
        return Optional.empty();
      }
      return Optional.of(target.toFile());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } catch (IOException e) {
      log.debug("Не удалось извлечь миниатюру обложки из {}: {}", mp3.getName(), e.getMessage());
      return Optional.empty();
    }
  }

  /**
   * Исполнитель и название для отправки аудио в Telegram. Берутся из тегов файла, а если их нет —
   * из имени вида «Исполнитель - Название».
   */
  public AudioTags readAudioTags(File file) {
    String performer = null;
    String title = null;
    try {
      Process process = new ProcessBuilder("ffprobe", "-v", "error", "-print_format", "json",
          "-show_entries", "format_tags=artist,title", file.getAbsolutePath())
          .redirectError(ProcessBuilder.Redirect.INHERIT)
          .start();
      String json = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) {
        JsonNode tags = mapper.readTree(json).path("format").path("tags");
        performer = textOrNull(tags, "artist");
        title = textOrNull(tags, "title");
      }
    } catch (Exception e) {
      log.debug("Не удалось прочитать теги {}: {}", file.getName(), e.getMessage());
    }
    String baseName = baseNameOf(file);
    int separator = baseName.indexOf(" - ");
    if (performer == null && separator > 0) {
      performer = baseName.substring(0, separator).trim();
    }
    if (title == null) {
      title = separator > 0 ? baseName.substring(separator + 3).trim() : baseName;
    }
    return new AudioTags(performer, title);
  }

  private static String textOrNull(JsonNode tags, String field) {
    // В разных контейнерах ключи тегов бывают в разном регистре
    for (var it = tags.fields(); it.hasNext(); ) {
      var entry = it.next();
      if (entry.getKey().equalsIgnoreCase(field) && !entry.getValue().asText("").isBlank()) {
        return entry.getValue().asText().trim();
      }
    }
    return null;
  }

  public record AudioTags(String performer, String title) {

  }

  /**
   * Режет файл на части не больше {@code limit} байт без перекодирования. Резать можно только по
   * ключевым кадрам, поэтому части получаются неравными: если какая-то вышла больше лимита,
   * режем мельче.
   *
   * @return части по порядку; все лежат в одной временной папке
   */
  public List<File> splitIntoParts(File input, OutputFormat format, long limit)
      throws IOException, InterruptedException {
    if (format == OutputFormat.WEBP) {
      throw new UserFacingException("Анимация WEBP получилась больше 50 МБ, а резать её на части "
          + "нельзя. Выберите качество пониже или вырежьте фрагмент");
    }
    MediaInfo info = probe(input);
    if (info.duration() == null || info.duration() <= 0) {
      throw new UserFacingException("Файл получился больше 50 МБ, и разрезать его не вышло");
    }
    long size = Files.size(input.toPath());
    // Запас на неравномерный битрейт и заголовки частей
    int parts = (int) Math.ceil(size / (limit * 0.9));
    String extension = format.getExtension();
    for (int attempt = 0; attempt < 5; attempt++) {
      double segmentSeconds = info.duration() / parts;
      Path outputDir = Files.createTempDirectory("media_");
      List<String> command = new ArrayList<>(List.of("ffmpeg", "-hide_banner", "-loglevel",
          "error", "-y", "-i", input.getAbsolutePath(), "-map", "0", "-c", "copy"));
      if (format == OutputFormat.MP4 && "hevc".equals(info.videoCodec())) {
        command.addAll(List.of("-tag:v", "hvc1"));
      }
      command.addAll(List.of("-f", "segment", "-segment_time", formatNumber(segmentSeconds),
          "-reset_timestamps", "1", "-segment_format", format == OutputFormat.MP4 ? "mp4"
              : extension));
      if (format == OutputFormat.MP4) {
        command.addAll(List.of("-segment_format_options", "movflags=+faststart"));
      }
      command.add(outputDir.resolve(baseNameOf(input) + "_part%03d." + extension).toString());
      run(command, outputDir);
      List<File> files;
      try (var stream = Files.list(outputDir)) {
        files = stream.map(Path::toFile).sorted(Comparator.comparing(File::getName)).toList();
      }
      if (!files.isEmpty() && files.stream().allMatch(file -> file.length() <= limit)) {
        log.info("{} разрезан на {} частей", input.getName(), files.size());
        return files;
      }
      YtDlpClient.deleteDirectory(outputDir);
      parts = (int) Math.ceil(parts * 1.5) + 1;
    }
    throw new UserFacingException("Файл получился больше 50 МБ, и разрезать его на части не "
        + "вышло. Выберите качество пониже или вырежьте фрагмент");
  }

  private MediaInfo probe(File file) throws IOException, InterruptedException {
    List<String> command = List.of("ffprobe", "-v", "error", "-print_format", "json",
        "-show_format", "-show_streams", file.getAbsolutePath());
    Process process = new ProcessBuilder(command)
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start();
    String json = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (!process.waitFor(1, TimeUnit.MINUTES) || process.exitValue() != 0) {
      process.destroyForcibly();
      throw new RuntimeException("ffprobe не смог прочитать файл " + file.getName());
    }
    JsonNode root = mapper.readTree(json);
    boolean hasVideo = false;
    boolean hasAudio = false;
    boolean hasCover = false;
    Double fps = null;
    String videoCodec = null;
    String pixFmt = null;
    String audioCodec = null;
    Integer width = null;
    Integer height = null;
    for (JsonNode stream : root.path("streams")) {
      String type = stream.path("codec_type").asText();
      if ("video".equals(type) && stream.path("disposition").path("attached_pic").asInt(0) == 1) {
        hasCover = true;
      }
      if ("audio".equals(type) && !hasAudio) {
        hasAudio = true;
        audioCodec = stream.path("codec_name").asText(null);
      } else if ("video".equals(type)
          && stream.path("disposition").path("attached_pic").asInt(0) == 0 && !hasVideo) {
        hasVideo = true;
        videoCodec = stream.path("codec_name").asText(null);
        pixFmt = stream.path("pix_fmt").asText(null);
        width = stream.path("width").asInt(0) > 0 ? stream.path("width").asInt() : null;
        height = stream.path("height").asInt(0) > 0 ? stream.path("height").asInt() : null;
        if (width != null && height != null && isRotated(stream)) {
          int swap = width;
          width = height;
          height = swap;
        }
        fps = parseRate(stream.path("avg_frame_rate").asText(null));
        if (fps == null) {
          fps = parseRate(stream.path("r_frame_rate").asText(null));
        }
      }
    }
    double duration = root.path("format").path("duration").asDouble(-1);
    JsonNode formatTags = root.path("format").path("tags");
    return new MediaInfo(hasVideo, hasAudio, hasCover, fps, duration > 0 ? duration : null,
        videoCodec, pixFmt, audioCodec, width, height, textOrNull(formatTags, "artist"),
        textOrNull(formatTags, "title"));
  }

  /**
   * Видео с телефона часто хранится повёрнутым на 90° с пометкой о повороте.
   */
  private static boolean isRotated(JsonNode stream) {
    int rotation = stream.path("tags").path("rotate").asInt(0);
    for (JsonNode sideData : stream.path("side_data_list")) {
      if (sideData.has("rotation")) {
        rotation = sideData.path("rotation").asInt(0);
      }
    }
    return Math.abs(rotation) % 180 == 90;
  }

  private Double parseRate(String rate) {
    if (rate == null || rate.isBlank()) {
      return null;
    }
    try {
      String[] parts = rate.split("/");
      double value = parts.length == 2
          ? Double.parseDouble(parts[0]) / Double.parseDouble(parts[1])
          : Double.parseDouble(parts[0]);
      return Double.isFinite(value) && value > 0 ? value : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private void run(List<String> command, Path outputDir) throws IOException, InterruptedException {
    Process process = new ProcessBuilder(command).inheritIO().start();
    if (!process.waitFor(downloadConfiguration.getFfmpegTimeoutMinutes(), TimeUnit.MINUTES)) {
      process.destroyForcibly();
      YtDlpClient.deleteDirectory(outputDir);
      throw new UserFacingException("Обработка заняла слишком много времени. "
          + "Попробуйте фрагмент покороче или качество пониже");
    }
    if (process.exitValue() != 0) {
      YtDlpClient.deleteDirectory(outputDir);
      throw new RuntimeException("ffmpeg завершился с кодом " + process.exitValue());
    }
  }

  /**
   * Подсовывает внешнюю обложку в MP3, не трогая уже сжатый звук. Временный файл обложки удаляется
   * в любом случае, чтобы папка исходника осталась пустой для общей очистки.
   */
  private File mp3WithExternalCover(File input, File coverFile) {
    Path outputDir = null;
    try {
      outputDir = Files.createTempDirectory("media_");
      File output = outputDir.resolve(baseNameOf(input) + ".mp3").toFile();
      List<String> command = List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
          "-i", input.getAbsolutePath(), "-i", coverFile.getAbsolutePath(),
          "-map", "0:a:0", "-map", "1:v:0", "-map_metadata", "0", "-c", "copy",
          "-id3v2_version", "3", "-metadata:s:v", "title=Album cover",
          "-metadata:s:v", "comment=Cover (front)", "-disposition:v:0", "attached_pic",
          output.getAbsolutePath());
      run(command, outputDir);
      return output;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      if (outputDir != null) {
        YtDlpClient.deleteDirectory(outputDir);
      }
      return input;
    } catch (IOException | RuntimeException e) {
      if (outputDir != null) {
        YtDlpClient.deleteDirectory(outputDir);
      }
      log.warn("Не удалось вшить внешнюю обложку в {}: {}", input.getName(), e.getMessage());
      return input;
    } finally {
      deleteQuietly(coverFile);
    }
  }

  private static File externalCoverOf(File input) {
    File dir = input.getParentFile();
    if (dir == null) {
      return null;
    }
    File cover = new File(dir, "cover.jpg");
    return cover.isFile() && cover.length() > 0 ? cover : null;
  }

  private static void deleteQuietly(File file) {
    if (file != null) {
      try {
        Files.deleteIfExists(file.toPath());
      } catch (IOException e) {
        log.debug("Не удалось удалить временный файл обложки {}: {}", file.getName(),
            e.getMessage());
      }
    }
  }

  private static String extensionOf(File file) {
    String name = file.getName();
    int dot = name.lastIndexOf('.');
    return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
  }

  private static String baseNameOf(File file) {
    String name = file.getName();
    int dot = name.lastIndexOf('.');
    return dot <= 0 ? name : name.substring(0, dot);
  }

  private static String formatNumber(double value) {
    return String.format(Locale.ROOT, "%.6f", value);
  }

  public static String formatSeconds(double seconds) {
    long total = (long) seconds;
    long hours = total / 3600;
    long minutes = total % 3600 / 60;
    long secs = total % 60;
    return hours > 0 ? String.format("%d:%02d:%02d", hours, minutes, secs)
        : String.format("%d:%02d", minutes, secs);
  }

  private record MediaInfo(boolean hasVideo, boolean hasAudio, boolean hasCover, Double fps,
                           Double duration, String videoCodec, String pixFmt, String audioCodec,
                           Integer width, Integer height, String artistTag, String titleTag) {

  }
}
