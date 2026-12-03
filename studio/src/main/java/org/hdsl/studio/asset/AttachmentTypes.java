package org.hdsl.studio.asset;

import java.util.Locale;
import org.jetbrains.annotations.Nullable;

/**
 * 附件上传的类型判定：浏览器给的 Content-Type 经常是 application/octet-stream，
 * 所以按扩展名兜底。图片 / 视频 / 音频 / 文本都收——与面板聊天附件保持同一套类型。
 */
public final class AttachmentTypes {

    private AttachmentTypes() {}

    /** 识别不了的类型返回 null（调用方回 415）。 */
    public static @Nullable String mimeOf(String fileName, @Nullable String contentType) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : "";
        String byExt = switch (ext) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            case "mp4", "m4v" -> "video/mp4";
            case "webm" -> "video/webm";
            case "mov" -> "video/quicktime";
            case "mkv" -> "video/x-matroska";
            case "mp3" -> "audio/mpeg";
            case "wav" -> "audio/wav";
            case "m4a" -> "audio/mp4";
            case "ogg" -> "audio/ogg";
            case "txt", "text", "log" -> "text/plain";
            case "md", "markdown" -> "text/markdown";
            case "csv" -> "text/csv";
            case "json" -> "application/json";
            case "yml", "yaml" -> "application/yaml";
            case "xml" -> "application/xml";
            case "pdf" -> "application/pdf";
            case "doc" -> "application/msword";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "ppt" -> "application/vnd.ms-powerpoint";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "xls" -> "application/vnd.ms-excel";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default -> null;
        };
        if (contentType != null) {
            String lowered = contentType.toLowerCase(Locale.ROOT);
            if (lowered.startsWith("image/") || lowered.startsWith("video/")
                    || lowered.startsWith("audio/") || lowered.startsWith("text/")
                    || lowered.equals("application/json") || lowered.equals("application/pdf")
                    || lowered.equals("application/yaml") || lowered.equals("application/xml")
                    || lowered.startsWith("application/vnd.") || lowered.equals("application/msword")
                    || lowered.equals("application/vnd.ms-excel")
                    || lowered.equals("application/vnd.ms-powerpoint")) {
                return lowered;
            }
        }
        return byExt;
    }

    /** 资产表里的 kind：image / video / audio / text。 */
    public static String kindOf(String mime) {
        int slash = mime.indexOf('/');
        String top = slash > 0 ? mime.substring(0, slash) : mime;
        return switch (top) {
            case "image", "video", "audio", "text" -> top;
            default -> mime.startsWith("application/") ? "document" : "text";
        };
    }

    public static boolean isTextLike(String mime) {
        return mime != null && (mime.startsWith("text/") || "application/json".equals(mime)
                || "application/yaml".equals(mime) || "application/xml".equals(mime));
    }

    /** 中文/空格文件名不要直接进 Content-Disposition；给个稳定的 ASCII 名字。 */
    public static String safeFileName(String id, String mime) {
        String ext = switch (mime == null ? "" : mime) {
            case "image/png" -> ".png";
            case "image/jpeg" -> ".jpg";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            case "video/mp4" -> ".mp4";
            case "video/webm" -> ".webm";
            case "video/quicktime" -> ".mov";
            case "video/x-matroska" -> ".mkv";
            case "audio/mpeg" -> ".mp3";
            case "audio/wav" -> ".wav";
            case "audio/mp4" -> ".m4a";
            case "audio/ogg" -> ".ogg";
            case "text/plain" -> ".txt";
            case "text/markdown" -> ".md";
            case "text/csv" -> ".csv";
            case "application/json" -> ".json";
            case "application/pdf" -> ".pdf";
            default -> ".bin";
        };
        return id + ext;
    }
}
