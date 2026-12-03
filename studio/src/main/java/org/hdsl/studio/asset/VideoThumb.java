package org.hdsl.studio.asset;

import java.nio.file.Path;
import java.time.Duration;
import org.hdsl.shared.VideoFrames;

/**
 * 视频抽帧的 Studio 适配层：ffmpeg 可执行文件的发现（PATH / {@code HDSL_FFMPEG_PATH}
 * / 系统属性）留在这里，真正的抽帧命令与超时语义在 {@link VideoFrames}——与面板
 * 转码库的缩略图是同一份源码，不再各写一套 ffmpeg 参数。
 *
 * <p>面板机器一般自带 ffmpeg；这里不内置二进制，只在 PATH 里找。找不到时明确
 * 告诉调用方，接口回 415，前端退回 &lt;video&gt; 元素自己出首帧。
 */
public final class VideoThumb {

    public enum Status { OK, NO_FFMPEG, FAILED }

    private VideoThumb() {}

    /** 抽首帧到 {@code output}；返回 OK 时输出文件存在且非空。 */
    public static Status extract(Path input, Path output, Duration timeout) {
        VideoFrames.Status status = VideoFrames.extract(
                Path.of(ffmpegExecutable()), input, output, 640, 0, timeout);
        return switch (status) {
            case OK -> Status.OK;
            case NO_FFMPEG -> Status.NO_FFMPEG;
            case FAILED -> Status.FAILED;
        };
    }

    /** 显式配置优先：系统属性便于测试/嵌入，环境变量跟面板的部署习惯一致。 */
    static String ffmpegExecutable() {
        String property = System.getProperty("hdsl.studio.ffmpeg");
        if (property != null && !property.isBlank()) return property;
        String env = System.getenv("HDSL_FFMPEG_PATH");
        if (env != null && !env.isBlank()) return env;
        return "ffmpeg";
    }
}
