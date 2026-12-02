package org.hdsl.studio.asset;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import org.hdsl.studio.db.Db;
import org.jetbrains.annotations.Nullable;

/**
 * 视频首帧缩略图的统一入口：素材页 /thumb、agent 的 asset_view、图片附件预览都从
 * 这里取。ffmpeg 抽帧有硬超时，结果缓存到 {@code assets/.thumbs/ffmpeg/<assetId>.png}
 * 并回写 asset.thumb_path；没有 ffmpeg 时明确告诉调用方（素材接口回 415）。
 */
public final class AssetThumbs {

    public static final Duration FFMPEG_TIMEOUT = Duration.ofSeconds(20);

    private AssetThumbs() {}

    public record Poster(@Nullable Path path, boolean noFfmpeg) {}

    /** 确保视频有首帧缩略图；调用方传素材 id、已解析的文件路径。 */
    public static Poster ensureVideoPoster(Db db, ArtifactStore store, String assetId, Path video) {
        Path cacheDir = store.root().resolve(".thumbs/ffmpeg");
        Path cached = cacheDir.resolve(assetId + ".png");
        try {
            if (Files.isRegularFile(cached) && Files.size(cached) > 0) {
                return new Poster(cached, false);
            }
            Files.createDirectories(cacheDir);
            Path temp = Files.createTempFile(store.root().resolve(".thumbs"), "video-", ".png");
            try {
                VideoThumb.Status status = VideoThumb.extract(video, temp, FFMPEG_TIMEOUT);
                if (status == VideoThumb.Status.NO_FFMPEG) {
                    return new Poster(null, true);
                }
                if (status != VideoThumb.Status.OK) return new Poster(null, false);
                // 同名并发请求：文件系统层面的原子替换，谁后到谁赢，内容一样。
                Files.move(temp, cached, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
            db.writeLock().lock();
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "UPDATE asset SET thumb_path = ? WHERE id = ?")) {
                ps.setString(1, ".thumbs/ffmpeg/" + assetId + ".png");
                ps.setString(2, assetId);
                ps.executeUpdate();
            } finally {
                db.writeLock().unlock();
            }
            return new Poster(cached, false);
        } catch (IOException | SQLException e) {
            return new Poster(null, false);
        }
    }
}
