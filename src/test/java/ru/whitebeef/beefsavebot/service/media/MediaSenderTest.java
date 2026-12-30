package ru.whitebeef.beefsavebot.service.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.methods.send.SendAudio;
import org.telegram.telegrambots.meta.api.objects.Message;
import org.telegram.telegrambots.meta.bots.AbsSender;
import ru.whitebeef.beefsavebot.model.OutputFormat;

class MediaSenderTest {

  @TempDir
  Path tempDir;

  @Test
  void mp3IsSentWithCoverThumbnailAndTempThumbnailDeleted() throws Exception {
    File mp3 = Files.writeString(tempDir.resolve("song.mp3"), "mp3").toFile();
    File thumb = Files.writeString(tempDir.resolve("thumb.jpg"), "jpg").toFile();
    MediaProcessingService media = mock(MediaProcessingService.class);
    when(media.readAudioTags(mp3))
        .thenReturn(new MediaProcessingService.AudioTags("Artist", "Song"));
    when(media.extractCoverThumbnail(mp3)).thenReturn(Optional.of(thumb));
    AbsSender bot = mock(AbsSender.class);
    when(bot.execute(any(SendAudio.class))).thenReturn(new Message());

    new MediaSender(media).send(bot, "42", null, mp3, OutputFormat.MP3, false);

    ArgumentCaptor<SendAudio> sent = ArgumentCaptor.forClass(SendAudio.class);
    verify(bot).execute(sent.capture());
    assertEquals("Artist", sent.getValue().getPerformer());
    assertEquals("Song", sent.getValue().getTitle());
    assertEquals(thumb, sent.getValue().getThumbnail().getNewMediaFile());
    assertFalse(thumb.exists(), "временная миниатюра должна удалиться после отправки");
  }

  @Test
  void mp3WithoutCoverIsSentWithoutThumbnail() throws Exception {
    File mp3 = Files.writeString(tempDir.resolve("song.mp3"), "mp3").toFile();
    MediaProcessingService media = mock(MediaProcessingService.class);
    when(media.readAudioTags(mp3))
        .thenReturn(new MediaProcessingService.AudioTags("Artist", "Song"));
    when(media.extractCoverThumbnail(mp3)).thenReturn(Optional.empty());
    AbsSender bot = mock(AbsSender.class);
    when(bot.execute(any(SendAudio.class))).thenReturn(new Message());

    new MediaSender(media).send(bot, "42", null, mp3, OutputFormat.MP3, false);

    ArgumentCaptor<SendAudio> sent = ArgumentCaptor.forClass(SendAudio.class);
    verify(bot).execute(sent.capture());
    assertNull(sent.getValue().getThumbnail());
  }
}
