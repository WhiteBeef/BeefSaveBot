package ru.whitebeef.beefsavebot.service.download;

import java.util.List;
import java.util.UUID;
import lombok.Getter;

@Getter
public class TrackMeta {

  private final String artist;
  private final String title;
  private final String album;
  private final List<String> coverUrls;

  public TrackMeta(String artist, String title, String album) {
    this(artist, title, album, List.of());
  }

  public TrackMeta(String artist, String title, String album, List<String> coverUrls) {
    this.artist = artist;
    this.title = title;
    this.album = album;
    this.coverUrls = coverUrls == null ? List.of() : List.copyOf(coverUrls);
  }

  public String fileNameBase() {
    String name = artist == null || artist.isBlank() ? title : artist + " - " + title;
    return sanitizeFileName(name);
  }

  private static String sanitizeFileName(String name) {
    String sanitized = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "").trim();
    if (sanitized.length() > 150) {
      sanitized = sanitized.substring(0, 150).trim();
    }
    return sanitized.isBlank() ? "audio_" + UUID.randomUUID() : sanitized;
  }
}
