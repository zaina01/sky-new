package com.sky.job.plugin.storage;

public class PluginPayloadTooLargeException extends IllegalArgumentException {
    public PluginPayloadTooLargeException(int actualBytes, int maxBytes, String limitSetting) {
        super("JSON payload is too large: UTF-8 size " + actualBytes
                + " bytes exceeds limit " + maxBytes + " bytes (setting: " + limitSetting + ")");
    }
}
