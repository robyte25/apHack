package com.robert.aphack.models;

public class UsageStat {
    public final String type;
    public final long billableBytes;
    public final long billableCount;
    public final long totalBytes;
    public final long totalCount;

    public UsageStat(String type, long billableBytes, long billableCount, long totalBytes, long totalCount) {
        this.type = type;
        this.billableBytes = billableBytes;
        this.billableCount = billableCount;
        this.totalBytes = totalBytes;
        this.totalCount = totalCount;
    }
}
