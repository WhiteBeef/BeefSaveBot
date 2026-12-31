package ru.whitebeef.beefsavebot.service.download;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.whitebeef.beefsavebot.configuration.DownloadConfiguration;
import ru.whitebeef.beefsavebot.dto.DownloadOptions;
import ru.whitebeef.beefsavebot.service.download.TiktokSlideshowFetcher.Slideshow;
import ru.whitebeef.beefsavebot.service.media.SlideshowBuilder;
import ru.whitebeef.beefsavebot.service.media.UserFacingException;

@Service
@Slf4j
public class TiktokDownloadService extends AbstractYtDlpDownloadService {

    private static final Predicate<String> PATTERN_PREDICATE = Pattern.compile(
                    "^https:\\/\\/(www\\.)?(vm\\.|vt\\.)?tiktok\\.com\\/.+$")
            .asMatchPredicate();

    private final TiktokSlideshowFetcher slideshowFetcher;
    private final SlideshowBuilder slideshowBuilder;

    public TiktokDownloadService(DownloadConfiguration downloadConfiguration,
            YtDlpClient ytDlpClient, TiktokSlideshowFetcher slideshowFetcher,
            SlideshowBuilder slideshowBuilder, CoverArtService coverArtService) {
        super(downloadConfiguration, ytDlpClient, coverArtService);
        this.slideshowFetcher = slideshowFetcher;
        this.slideshowBuilder = slideshowBuilder;
    }

    /**
     * Фото-посты (слайд-шоу) yt-dlp не поддерживает: для них склеиваем видео из картинок
     * под музыку поста.
     */
    @Override
    public File downloadVideo(String url, DownloadOptions options) {
        String resolved = slideshowFetcher.resolve(url);
        if (TiktokSlideshowFetcher.isPhotoUrl(resolved)) {
            return downloadSlideshow(resolved, options);
        }
        try {
            return super.downloadVideo(url, options);
        } catch (UnsupportedUrlException e) {
            // Ссылку не удалось раскрыть заранее, но это может быть слайд-шоу
            return downloadSlideshow(resolved, options);
        } catch (UserFacingException e) {
            throw e;
        } catch (RuntimeException e) {
            // yt-dlp сломался на стороне TikTok (например, страница-заглушка) — качаем сами
            log.warn("yt-dlp не скачал {}: {}. Пробую напрямую", url, e.getMessage());
            File file = downloadDirectly(resolved, options);
            if (file == null) {
                throw e;
            }
            return file;
        }
    }

    /**
     * Скачивание без yt-dlp по прямой ссылке со страницы поста или из tikwm.com.
     *
     * @return файл или {@code null}, если ссылку получить не удалось
     */
    private File downloadDirectly(String url, DownloadOptions options) {
        TiktokSlideshowFetcher.VideoPost post = slideshowFetcher.fetchVideo(url);
        if (post == null) {
            return null;
        }
        Path dir = null;
        try {
            dir = Files.createTempDirectory("ytdlp_tiktok_");
            String title = post.title() == null ? "" : post.title().replaceAll("#\\S+", "").trim();
            String id = TiktokSlideshowFetcher.postId(url);
            Path target = dir.resolve(YtDlpClient.sanitizeFileName(
                title.length() > 60 ? title.substring(0, 60) : title,
                "tiktok_" + (id != null ? id : UUID.randomUUID())) + ".mp4");
            slideshowFetcher.download(post.videoUrl(), target);
            if (Files.size(target) > options.maxSourceBytes()) {
                throw new UserFacingException("Видео больше "
                    + options.maxSourceBytes() / 1024 / 1024 + " МБ :(");
            }
            return target.toFile();
        } catch (UserFacingException e) {
            YtDlpClient.deleteDirectory(dir);
            throw e;
        } catch (Exception e) {
            log.warn("Не удалось скачать видео TikTok напрямую: {}", e.getMessage());
            YtDlpClient.deleteDirectory(dir);
            return null;
        }
    }

    private File downloadSlideshow(String url, DownloadOptions options) {
        log.info("Слайд-шоу TikTok: {}", url);
        Slideshow slideshow = slideshowFetcher.fetch(url);
        Path dir = null;
        try {
            dir = Files.createTempDirectory("ytdlp_slideshow_");
            Path music = null;
            if (slideshow.musicUrl() != null) {
                try {
                    music = dir.resolve("music.mp3");
                    slideshowFetcher.download(slideshow.musicUrl(), music);
                } catch (Exception e) {
                    log.warn("Не удалось скачать музыку слайд-шоу: {}", e.getMessage());
                    music = null;
                }
            }
            String baseName = fileNameBase(slideshow, url);
            if (options.audioOnly()) {
                if (music == null) {
                    throw new UserFacingException("В этом слайд-шоу нет музыки");
                }
                Path named = dir.resolve(baseName + ".mp3");
                Files.move(music, named);
                return named.toFile();
            }

            List<Path> images = new ArrayList<>();
            List<Photo> photos = slideshow.images();
            for (int i = 0; i < photos.size() && i < SlideshowBuilder.MAX_SLIDES; i++) {
                Photo photo = photos.get(i);
                Path image = dir.resolve(String.format("slide_%03d%s", i,
                    imageExtension(photo.getUrl())));
                try {
                    slideshowFetcher.downloadImage(photo.getUrls(), image);
                    images.add(image);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw e;
                } catch (IOException e) {
                    log.warn("Не удалось скачать слайд {}: {}", i + 1, e.getMessage());
                    throw new UserFacingException("Не удалось скачать картинку " + (i + 1)
                        + " из " + photos.size() + ". Попробуйте ещё раз");
                }
            }
            if (images.isEmpty()) {
                throw new UserFacingException("Не удалось скачать картинки слайд-шоу");
            }
            File video = slideshowBuilder.build(images, music, options.quality(), dir, baseName);
            // Исходники больше не нужны, в директории остаётся только видео
            for (Path image : images) {
                Files.deleteIfExists(image);
            }
            if (music != null) {
                Files.deleteIfExists(music);
            }
            return video;
        } catch (UserFacingException e) {
            YtDlpClient.deleteDirectory(dir);
            throw e;
        } catch (IOException | InterruptedException | RuntimeException e) {
            YtDlpClient.deleteDirectory(dir);
            throw new RuntimeException("Не удалось собрать слайд-шоу: " + e.getMessage(), e);
        }
    }

    private static String fileNameBase(Slideshow slideshow, String url) {
        String id = TiktokSlideshowFetcher.postId(url);
        String fallback = "tiktok_" + (id != null ? id : UUID.randomUUID());
        String title = slideshow.title() == null ? "" : slideshow.title()
            .replaceAll("#\\S+", "").trim();
        return YtDlpClient.sanitizeFileName(title.length() > 60 ? title.substring(0, 60) : title,
            fallback);
    }

    private static String imageExtension(String url) {
        String lower = url.toLowerCase();
        if (lower.contains(".webp")) {
            return ".webp";
        }
        if (lower.contains(".png")) {
            return ".png";
        }
        if (lower.contains(".heic")) {
            return ".heic";
        }
        return ".jpg";
    }

    @Override
    protected boolean isCompatibleVideoCodec(String codec) {
        return codec.startsWith("h265") || codec.startsWith("h264");
    }

    @Override
    protected boolean isCompatibleAudioCodec(String codec) {
        return codec.startsWith("aac");
    }

    @Override
    protected int maxDimension() {
        return downloadConfiguration.getMaxResolution();
    }

    @Override
    public boolean canDownloadVideo(String url) {
        return PATTERN_PREDICATE.test(url);
    }

    @Override
    public List<String> getSupportedSites() {
        return List.of("Tiktok (видео и слайд-шоу)");
    }
}
