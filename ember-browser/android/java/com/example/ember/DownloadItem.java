package com.example.ember;

import org.json.JSONObject;

/** Model catatan unduhan yang disinkronkan dengan core Rust. */
final class DownloadItem {
    static final String ENGINE_ARIA2 = "aria2";
    static final String ENGINE_HLS = "hls";
    static final String ENGINE_DASH = "dash";
    static final String ENGINE_DM = "dm";

    static final String STATUS_QUEUED = "queued";
    static final String STATUS_ACTIVE = "active";
    static final String STATUS_PAUSED = "paused";
    static final String STATUS_COMPLETE = "complete";
    static final String STATUS_ERROR = "error";

    long id;
    String gid = "";
    String engine = ENGINE_ARIA2;
    String url = "";
    String filename = "";
    String path = "";
    String contentUri = "";
    String mime = "";
    String kind = "file";
    String referer = "";
    String userAgent = "";
    String streamId = "";
    String status = STATUS_QUEUED;
    long total;
    long done;
    long speed;
    int connections;
    String error = "";
    long createdAt;
    long updatedAt;

    boolean isActive() {
        return STATUS_ACTIVE.equals(status) || STATUS_QUEUED.equals(status);
    }

    boolean isPaused() {
        return STATUS_PAUSED.equals(status);
    }

    boolean isComplete() {
        return STATUS_COMPLETE.equals(status);
    }

    boolean isError() {
        return STATUS_ERROR.equals(status);
    }

    boolean isFinished() {
        return isComplete() || isError();
    }

    int progressPermille() {
        if (total <= 0) return 0;
        return (int) Math.max(0, Math.min(1000, done * 1000L / total));
    }

    String toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("id", id);
            obj.put("gid", gid);
            obj.put("engine", engine);
            obj.put("url", url);
            obj.put("filename", filename);
            obj.put("path", path);
            obj.put("content_uri", contentUri);
            obj.put("mime", mime);
            obj.put("kind", kind);
            obj.put("referer", referer);
            obj.put("user_agent", userAgent);
            obj.put("stream_id", streamId);
            obj.put("status", status);
            obj.put("total", total);
            obj.put("done", done);
            obj.put("speed", speed);
            obj.put("connections", connections);
            obj.put("error", error);
            obj.put("created_at", createdAt);
            obj.put("updated_at", updatedAt);
        } catch (Exception ignored) {
        }
        return obj.toString();
    }

    static DownloadItem fromJson(JSONObject obj) {
        DownloadItem item = new DownloadItem();
        item.id = obj.optLong("id");
        item.gid = obj.optString("gid", "");
        item.engine = obj.optString("engine", ENGINE_ARIA2);
        item.url = obj.optString("url", "");
        item.filename = obj.optString("filename", "");
        item.path = obj.optString("path", "");
        item.contentUri = obj.optString("content_uri", "");
        item.mime = obj.optString("mime", "");
        item.kind = obj.optString("kind", "file");
        item.referer = obj.optString("referer", "");
        item.userAgent = obj.optString("user_agent", "");
        item.streamId = obj.optString("stream_id", "");
        item.status = obj.optString("status", STATUS_QUEUED);
        item.total = obj.optLong("total");
        item.done = obj.optLong("done");
        item.speed = obj.optLong("speed");
        item.connections = obj.optInt("connections");
        item.error = obj.optString("error", "");
        item.createdAt = obj.optLong("created_at");
        item.updatedAt = obj.optLong("updated_at");
        return item;
    }
}
