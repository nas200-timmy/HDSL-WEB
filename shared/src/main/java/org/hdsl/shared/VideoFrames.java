package org.hdsl.shared;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 从视频抽一帧缩略图（面板转码库与 Studio 素材页共用）。
 *
 * <p>两边调用的是同一个 ffmpeg 命令：`-ss` 定位（0 = 首帧）、`-frames:v 1`、
 * `scale=W:-2`、`-f image2`，输出格式由目标文件扩展名决定。找不到 ffmpeg
 * 时返回 {@link Status#NO_FFMPEG}，由调用方转成 415 / 退回浏览器首帧；
 * 超时与退出码非零返回 {@link Status#FAILED}，输出文件由调用方清理。
 *
 * <p>根项目（Java 17，面板转码）与 studio 子项目（Java 21）各编译一次这份
 * 源码，命令与超时语义因此不会漂移。
 */
public final class VideoFrames {

    public enum Status { OK, NO_FFMPEG, FAILED }

    private VideoFrames() {
    }

    /**
     * 抽一帧到 {@code output}。
     *
     * @param ffmpeg   ffmpeg 可执行文件
     * @param input    视频文件
     * @param output   目标图片；扩展名决定编码（jpg / png）
     * @param width    目标宽度，夹到 80..1280
     * @param seek     定位秒数，<= 0 表示首帧
     * @param timeout  硬超时
     * @return 抽取结果
     */
    public static Status extract(Path ffmpeg, Path input, Path output, int width,
                                 double seek, Duration timeout) {
        if (ffmpeg == null || input == null || output == null
                || !Files.isRegularFile(input)) {
            return Status.FAILED;
        }
        int w = Math.max(80, Math.min(1280, width));
        List<String> command = new ArrayList<>();
        command.add(ffmpeg.toString());
        command.add("-y");
        command.add("-nostdin");
        command.add("-hide_banner");
        command.add("-loglevel");
        command.add("error");
        if (seek > 0) {
            command.add("-ss");
            command.add(String.format(Locale.ROOT, "%.3f", seek));
        }
        command.add("-i");
        command.add(input.toAbsolutePath().toString());
        command.add("-frames:v");
        command.add("1");
        command.add("-an");
        command.add("-sn");
        command.add("-vf");
        command.add("scale=" + w + ":-2");
        // JPEG 缩略图的质量；PNG 编码器会忽略它。
        command.add("-q:v");
        command.add("3");
        command.add("-f");
        command.add("image2");
        command.add(output.toAbsolutePath().toString());

        Process process;
        try {
            process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException e) {
            // 可执行文件不存在 / 不可执行：这台机器没有 ffmpeg。
            return Status.NO_FFMPEG;
        }
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                return Status.FAILED;
            }
            if (process.exitValue() != 0) {
                return Status.FAILED;
            }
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
}
