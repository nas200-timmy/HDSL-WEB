package org.hdsl.studio.asset;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 用 ffmpeg 从视频抽首帧当缩略图（素材页的海报图）。
 *
 * <p>面板机器一般自带 ffmpeg；这里不内置二进制，只在 PATH（或
 * {@code HDSL_FFMPEG_PATH} / 系统属性 {@code hdsl.studio.ffmpeg}）里找。
 * 找不到时明确告诉调用方，接口回 415，前端退回 &lt;video&gt; 元素自己出首帧。
 *
 * <p>调用有硬超时，输出写临时文件，失败/超时都会清理；ffmpeg 的
 * stdout/stderr 直接丢弃，避免管道写满把进程卡死。
 */
public final class VideoThumb {

    public enum Status { OK, NO_FFMPEG, FAILED }

    private VideoThumb() {}

    /** 抽首帧到 {@code output}；返回 OK 时输出文件存在且非空。 */
    public static Status extract(Path input, Path output, Duration timeout) {
        if (input == null || !Files.isRegularFile(input)) return Status.FAILED;
        List<String> command = List.of(
                ffmpegExecutable(),
                "-hide_banner",
                "-loglevel", "error",
                "-nostdin",
                "-y",
                "-i", input.toAbsolutePath().toString(),
                "-frames:v", "1",
                "-an",
                "-sn",
                "-vf", "scale=640:-2",
                output.toAbsolutePath().toString());
        Process process;
        try {
            process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException e) {
            // 可执行文件不存在 / 不可执行：面板机器没有 ffmpeg。
            return Status.NO_FFMPEG;
        }
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                return Status.FAILED;
            }
            if (process.exitValue() != 0) return Status.FAILED;
            return Files.isRegularFile(output) && Files.size(output) > 0
                    ? Status.OK : Status.FAILED;
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return Status.FAILED;
        } catch (IOException e) {
            return Status.FAILED;
        }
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
