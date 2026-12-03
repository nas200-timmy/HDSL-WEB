package org.hdsl.studio.asset;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ffmpeg 抽帧：找不到可执行文件时明确返回 NO_FFMPEG，调用方据此回 415。 */
class VideoThumbTest {

    @TempDir
    Path dir;

    @AfterEach
    void clearProperty() {
        System.clearProperty("hdsl.studio.ffmpeg");
    }

    @Test
    void missingExecutableIsReportedSeparately() throws Exception {
        System.setProperty("hdsl.studio.ffmpeg", dir.resolve("no-such-ffmpeg").toString());
        Path input = dir.resolve("input.mp4");
        Files.writeString(input, "not a real video");
        assertEquals(VideoThumb.Status.NO_FFMPEG,
                VideoThumb.extract(input, dir.resolve("out.png"), Duration.ofSeconds(2)));
    }

    @Test
    void runsTheConfiguredExecutableWithTimeout() throws Exception {
        assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows"),
                "the fake ffmpeg is a POSIX shell script");
        Path source = dir.resolve("source.png");
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(image, "PNG", source.toFile());

        Path script = dir.resolve("fake-ffmpeg.sh");
        Files.writeString(script, "#!/bin/sh\n"
                + "out=\"\"\n"
                + "for arg in \"$@\"; do out=\"$arg\"; done\n"
                + "cp '" + source.toAbsolutePath() + "' \"$out\"\n");
        script.toFile().setExecutable(true);
        System.setProperty("hdsl.studio.ffmpeg", script.toString());

        Path input = dir.resolve("input.mp4");
        Files.writeString(input, "not a real video");
        Path output = dir.resolve("thumb.png");
        assertEquals(VideoThumb.Status.OK,
                VideoThumb.extract(input, output, Duration.ofSeconds(5)));
        assertTrue(Files.isRegularFile(output));
    }
}
