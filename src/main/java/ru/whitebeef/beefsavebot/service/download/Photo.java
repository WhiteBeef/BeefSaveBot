package ru.whitebeef.beefsavebot.service.download;

import java.util.List;
import lombok.Getter;

@Getter
public class Photo {

  private final List<String> urls;

  public Photo(List<String> urls) {
    this.urls = List.copyOf(urls);
  }

  public String getUrl() {
    return urls.get(0);
  }
}
