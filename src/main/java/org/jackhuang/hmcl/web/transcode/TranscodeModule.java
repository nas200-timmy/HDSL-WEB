/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.transcode;

import org.jackhuang.hmcl.dsh.BuildToolchainManager;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.event.EventBus;
import org.jackhuang.hmcl.web.transcode.media.MediaBrowser;
import org.jackhuang.hmcl.web.transcode.media.MediaLibrary;
import org.jackhuang.hmcl.web.transcode.media.MediaPlayback;
import org.jackhuang.hmcl.web.transcode.preset.PresetStore;
import org.jackhuang.hmcl.web.transcode.quality.QualityService;
import org.jackhuang.hmcl.web.transcode.queue.TranscodeQueue;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegBuildKit;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegFullBuildCatalog;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegFullBuildKit;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegCatalog;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegInstaller;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegRuntimeManager;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegToolchainManager;
import org.jackhuang.hmcl.web.transcode.runtime.TranscodeRuntime;
import org.jackhuang.hmcl.web.transcode.tools.TranscodeTools;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.file.Path;

/// The transcode module's collaborators, assembled once with the server.
///
/// Keeping them in one object is what lets later commits add the preset store and
/// the queue without threading four more constructor arguments through the servlet.
/// Nothing here touches the disk or starts a process until a request or an explicit
/// enable asks for it.
@NotNullByDefault
public final class TranscodeModule {

    private static volatile TranscodeModule sharedInstance;

    /// The single module instance assembled with the server. Process-internal
    /// tools use it so the agent drives the exact same queue / runtime manager
    /// the web page sees (never a second competing queue instance).
    public static @org.jetbrains.annotations.Nullable TranscodeModule shared() {
        return sharedInstance;
    }

    public static void setShared(TranscodeModule module) {
        sharedInstance = module;
    }

    private final ServerConfig config;
    private final TranscodeFeatureState feature;
    private final TranscodeRuntime runtime;
    private final MediaBrowser media;
    private final MediaLibrary library;
    private final MediaPlayback playback;
    private final PresetStore presets;
    private final TranscodeQueue queue;
    private final TranscodeTools tools;
    private final QualityService quality;
    private final FfmpegInstaller installer;
    private final FfmpegCatalog.Catalog catalog;
    private final FfmpegRuntimeManager runtimeManager;
    private final FfmpegToolchainManager toolchains;
    private final FfmpegBuildKit buildKit;
    private final FfmpegFullBuildCatalog.Catalog fullBuildCatalog;
    private final FfmpegFullBuildKit fullBuildKit;

    public TranscodeModule(ServerConfig config, EventBus eventBus) {
        this.config = config;
        this.feature = new TranscodeFeatureState(TranscodePaths.featureFile(config));
        this.runtime = new TranscodeRuntime(config);
        this.media = new MediaBrowser(runtime);
        this.library = new MediaLibrary(runtime, TranscodePaths.dataDir(config).resolve("media-cache"));
        this.playback = new MediaPlayback(runtime, TranscodePaths.dataDir(config).resolve("media-playback"));
        this.presets = new PresetStore(TranscodePaths.dataDir(config).resolve("presets"));
        this.queue = new TranscodeQueue(this, eventBus);
        this.tools = new TranscodeTools(this);
        this.quality = new QualityService(this);
        this.catalog = FfmpegCatalog.load(catalogPath(config));
        this.runtimeManager = new FfmpegRuntimeManager(
                TranscodePaths.dataDir(config).resolve("tools").resolve("ffmpeg"), catalog);
        this.toolchains = new FfmpegToolchainManager(config.dataDir.resolve("toolchains"));
        Path ffmpegToolsDir = TranscodePaths.dataDir(config).resolve("tools").resolve("ffmpeg");
        Path transcodeLogsDir = TranscodePaths.dataDir(config).resolve("logs");
        this.buildKit = new FfmpegBuildKit(
                ffmpegToolsDir, runtimeManager, toolchains, transcodeLogsDir);
        this.fullBuildCatalog = FfmpegFullBuildCatalog.load();
        this.fullBuildKit = new FfmpegFullBuildKit(
                ffmpegToolsDir, runtimeManager, toolchains, transcodeLogsDir);
        this.runtimeManager.setBinaryMirror(() -> config.transcode.binaryMirror);
        this.buildKit.setSourceMirror(() -> config.transcode.sourceMirror);
        this.fullBuildKit.setSourceMirror(() -> config.transcode.sourceMirror);
        this.toolchains.setToolchainMirror(() -> config.transcode.toolchainMirror);
        // The bootstrap page installs the same portable toolchain through the
        // shared manager, so it must see the same mirror prefix.
        BuildToolchainManager.defaultManager()
                .setMirror(() -> config.transcode.toolchainMirror);
        this.installer = new FfmpegInstaller(this);
        if (feature.enabled()) {
            queue.start();
        }
        setShared(this);
    }

    public ServerConfig config() {
        return config;
    }

    public TranscodeFeatureState feature() {
        return feature;
    }

    public TranscodeRuntime runtime() {
        return runtime;
    }

    public MediaBrowser media() {
        return media;
    }

    public MediaLibrary library() {
        return library;
    }

    public MediaPlayback playback() {
        return playback;
    }

    public PresetStore presets() {
        return presets;
    }

    public TranscodeQueue queue() {
        return queue;
    }

    public TranscodeTools tools() {
        return tools;
    }

    public QualityService quality() {
        return quality;
    }

    public FfmpegInstaller installer() {
        return installer;
    }

    public FfmpegCatalog.Catalog catalog() {
        return catalog;
    }

    public FfmpegRuntimeManager runtimeManager() {
        return runtimeManager;
    }

    public FfmpegToolchainManager toolchains() {
        return toolchains;
    }

    public FfmpegBuildKit buildKit() {
        return buildKit;
    }

    public FfmpegFullBuildCatalog.Catalog fullBuildCatalog() {
        return fullBuildCatalog;
    }

    public FfmpegFullBuildKit fullBuildKit() {
        return fullBuildKit;
    }

    private static @org.jetbrains.annotations.Nullable Path catalogPath(ServerConfig config) {
        String configured = config.transcode.ffmpegCatalog;
        if (configured == null || configured.isBlank()) {
            return null;
        }
        try {
            return Path.of(configured.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    public Path dataDir() {
        return TranscodePaths.dataDir(config);
    }

    public Path mediaRoot() {
        return TranscodePaths.mediaRoot(config);
    }
}