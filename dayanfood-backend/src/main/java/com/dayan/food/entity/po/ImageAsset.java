package com.dayan.food.entity.po;

import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
public class ImageAsset {
    private Long id;
    private String originalUrl;
    private int originalWidth;
    private int originalHeight;
    private String status;
    private String variant320Url;
    private String variant640Url;
    private String variant1280Url;
    private int processorVersion;
    private Long ownerUserId;
    private long byteSize;

    public ImageAsset(String originalUrl, int originalWidth, int originalHeight) {
        this(originalUrl, originalWidth, originalHeight, null, 0L);
    }

    public ImageAsset(String originalUrl, int originalWidth, int originalHeight, Long ownerUserId, long byteSize) {
        this.originalUrl = originalUrl;
        this.originalWidth = originalWidth;
        this.originalHeight = originalHeight;
        this.status = "PENDING";
        this.processorVersion = 1;
        this.ownerUserId = ownerUserId;
        this.byteSize = byteSize;
    }
}
