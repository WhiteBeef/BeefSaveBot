# project_info

## Overview
Telegram-бот и HTTP API (Spring Boot, Java 21, Maven) для скачивания видео/аудио через yt-dlp и обработки через ffmpeg.

## Conventions
- Пользователь просит коммитить всегда, когда задача закончена и проверена, не спрашивая разрешения на коммит.

## Decisions & gotchas
- Обложки в MP3: прямые MP3 (`YandexMusicDownloadService`, `YtDlpAudioDownloader`) вшивают обложку через `CoverArtService` сразу при скачивании (перебор URL-кандидатов до первого успешного, конвертация в JPEG, удаление временного `cover.jpg`). Для двухшагового MP3 из YouTube `AbstractYtDlpDownloadService` при `audioOnly` кладёт `cover.jpg` в ту же temp-папку, что и звук, а `MediaProcessingService` вшивает его при конвертации (или remux `-c copy` на пути early-return) и удаляет файл картинки — иначе `TelegramBotService.cleanup`/`BeefSaveApiController.cleanup` не смогут удалить temp-папку. Уже вшитая обложка переносится при конвертации/обрезке через `hasCover` в `probe`. Отдельно для картинки в пузыре аудио Telegram `MediaSender` передаёт `SendAudio.thumbnail` (JPEG ≤320×320 и ≤200 КБ через `extractCoverThumbnail`); это работает только при multipart-загрузке, поэтому служебная загрузка в инлайн тоже сразу сохраняет миниатюру в `file_id`.
- MP3 из обычного YouTube (`YoutubeDownloadService`) кодируется в два шага: yt-dlp качает аудиоконтейнер (m4a/webm), затем `MediaProcessingService` конвертирует его через ffmpeg. Поэтому название канала прокидывается в тег `artist` через два места: `audioOnlyDownloadArgs()` передаёт yt-dlp `--embed-metadata --parse-metadata` с `meta_artist = channel,uploader` (перекрывает `artists`/`artist` трека), а `MediaProcessingService` читает теги исходника через ffprobe и явно пишет `-metadata artist=...` в MP3. На YouTube Music (`music.youtube.com`, `YtDlpAudioDownloader`) исполнителем остаётся исполнитель трека.
- На машине разработчика системный `java` может быть новее JDK 21, а ffmpeg может отсутствовать в `PATH` (тесты `MediaProcessingServiceTest` при этом скипаются через `assumeTrue`).
- В слайд-шоу из JPEG одного `-pix_fmt yuv420p` мало: ffmpeg сохраняет full-range `yuvj420p`. В `SlideshowBuilder` нужен `scale=out_range=limited`; тест также проверяет H.264 High и AAC 44.1 кГц. Музыку Instagram ищем рекурсивно во всём сыром посте, потому что `clips_metadata` может быть вложена в элемент карусели. Ключ `instagram-photo-v2` отсекает старые кэшированные MP4 без звука/с несовместимым диапазоном цвета.
