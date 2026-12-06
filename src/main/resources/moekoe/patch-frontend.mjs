#!/usr/bin/env node
// HDSL-web first-party patch for MoeKoe Music (GPL-2.0-only, same license as
// the upstream files it modifies).
//
// Adds a "NAS 媒体库" source to the local-music view: the tracks come from the
// panel-side media root (served by the patched docker/app.js as /library/* and
// /media/*) and play by URL, so the browser's File System Access API — which
// can only reach the *visitor's* disk, never the server's — is not involved.
//
// Every edit is an exact-anchor replacement: when upstream rewrites a passage
// the anchor disappears and this script fails loudly instead of silently
// producing a half-patched app. Re-running is safe (applied edits are
// recognised and skipped).
//
// Usage: node patch-frontend.mjs   (cwd = the MoeKoe Music source root)

import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const root = process.cwd();
let failures = 0;

function patchFile(file, edits) {
	const path = join(root, file);
	let text;
	try {
		text = readFileSync(path, 'utf8');
	} catch (error) {
		console.error(`FAIL ${file}: ${error.message}`);
		failures += 1;
		return;
	}
	for (const edit of edits) {
		if (text.includes(edit.replacement)) {
			console.log(`ok   ${file}: already patched (${edit.name})`);
			continue;
		}
		const hits = text.split(edit.anchor).length - 1;
		if (hits !== 1) {
			console.error(`FAIL ${file}: anchor "${edit.name}" found ${hits} times (expected 1) — upstream changed?`);
			failures += 1;
			continue;
		}
		text = text.replace(edit.anchor, edit.replacement);
		console.log(`ok   ${file}: ${edit.name}`);
	}
	writeFileSync(path, text);
}

// ---------------------------------------------------------------------------
// src/components/player/songQueue/LocalMusicQueue.js
//
// The queue resolves every local track to a File (File System Access API) and
// then object-URLs it. A NAS track carries `url` instead: skip the File
// resolution and hand the server address to the <audio> element untouched.
// ---------------------------------------------------------------------------

patchFile('src/components/player/songQueue/LocalMusicQueue.js', [
	{
		name: 'single-add resolves NAS tracks by URL',
		anchor: `            const hasCurrentFile = isLocalFile(localItem.file);
            const localFile = await resolveLocalSongFile(localItem, localHash);
            if (!localFile) return { error: true };`,
		replacement: `            const hasCurrentFile = isLocalFile(localItem.file);
            const nasUrl = typeof localItem.url === 'string' && localItem.url ? localItem.url : '';
            const localFile = nasUrl ? null : await resolveLocalSongFile(localItem, localHash);
            if (!localFile && !nasUrl) return { error: true };`
	},
	{
		name: 'single-add cover falls back to the track cover URL',
		anchor: `            const localCover = hasCurrentFile || hasCachedCover
                ? getLocalSongCover(localItem)
                : await readLocalSongCover(localFile);`,
		replacement: `            const localCover = nasUrl || hasCurrentFile || hasCachedCover
                ? getLocalSongCover(localItem)
                : await readLocalSongCover(localFile);`
	},
	{
		name: 'single-add plays the server URL directly',
		anchor: `            // 创建本地文件的 URL
            const url = URL.createObjectURL(localFile);`,
		replacement: `            // 创建本地文件的 URL（NAS 曲目直接使用服务器地址，可拖动进度）
            const url = nasUrl || URL.createObjectURL(localFile);`
	},
	{
		name: 'playlist-add resolves NAS tracks by URL',
		anchor: `                const localFile = await resolveLocalSongFile(item, localHash);
                if (!localFile) continue;`,
		replacement: `                const nasUrl = typeof item.url === 'string' && item.url ? item.url : '';
                const localFile = nasUrl ? null : await resolveLocalSongFile(item, localHash);
                if (!localFile && !nasUrl) continue;`
	}
]);

// ---------------------------------------------------------------------------
// src/components/Header.vue
//
// 音乐库（/library）的路由带 requiresAuth —— 未登录点进去只会被弹到登录页，
// 而本地音乐页（/LocalMusic，含 NAS 媒体库）本身**没有**登录门禁。导航里补一个
// 直达入口，不登录也能听本地/NAS 音乐；云收藏仍走原来的登录门。
// ---------------------------------------------------------------------------

patchFile('src/components/Header.vue', [
	{
		name: 'auth-free local-music entry',
		anchor: `                <router-link to="/library">{{ $t('yin-le-ku') }}</router-link>`,
		replacement: `                <router-link to="/library">{{ $t('yin-le-ku') }}</router-link>
                <!-- HDSL：本地音乐（含 NAS 媒体库）不需要登录；音乐库的云收藏仍走登录门禁。 -->
                <router-link to="/LocalMusic">本地音乐</router-link>`
	}
]);

// ---------------------------------------------------------------------------
// src/views/LocalMusic.vue
//
// 1. createRuntimeTrack prefers a track's own cover URL (NAS covers come from
//    /library/cover) over the default art.
// 2. A "NAS 媒体库" button next to the folder picker.
// 3. The loader: /library/scan → the view's own track shape, with `url` and
//    `cover` pointing at the patched server.
// ---------------------------------------------------------------------------

patchFile('src/views/LocalMusic.vue', [
	{
		name: 'runtime track keeps a server cover URL',
		anchor: `const createRuntimeTrack = (track) => {
    let cover = DEFAULT_COVER;`,
		replacement: `const createRuntimeTrack = (track) => {
    let cover = track.cover || DEFAULT_COVER;`
	},
	{
		name: 'NAS library button',
		anchor: `                        <button class="upload-btn" @click="selectFolder" :disabled="loading">
                            <i class="fas fa-folder-open"></i> {{ currentFolder ? '重新选择文件夹' : '选择音乐文件夹' }}
                        </button>`,
		replacement: `                        <button class="upload-btn" @click="selectFolder" :disabled="loading">
                            <i class="fas fa-folder-open"></i> {{ currentFolder ? '重新选择文件夹' : '选择音乐文件夹' }}
                        </button>
                        <button class="upload-btn" @click="loadNasLibrary" :disabled="loading" v-if="nasAvailable">
                            <i class="fas fa-server"></i> NAS 媒体库
                        </button>`
	},
	{
		name: 'NAS library loader',
		anchor: `// 选择文件夹
const selectFolder = async () => {`,
		replacement: `// HDSL NAS：面板媒体库（安装补丁注入；上游没有这段）。
// 曲目由面板媒体根通过 /library/* 提供，播放走 /media/* 的服务器地址。
const nasAvailable = ref(false);
fetch('library/available')
    .then((r) => (r.ok ? r.json() : null))
    .then((d) => { nasAvailable.value = Boolean(d && d.available); })
    .catch(() => {});
const loadNasLibrary = async () => {
    try {
        loading.value = true;
        const response = await fetch('library/scan');
        if (!response.ok) throw new Error('HTTP ' + response.status);
        const data = await response.json();
        const tracks = (data.tracks || []).map((item) => ({
            cacheKey: 'nas:' + item.path,
            hash: 'nas_' + item.path,
            name: item.file || item.path,
            displayName: item.title || item.file || item.path,
            author: item.artist || '未知艺术家',
            duration: item.duration || 0,
            size: item.size || 0,
            url: 'media/' + String(item.path).split('/').map(encodeURIComponent).join('/'),
            cover: item.hasCover ? ('library/cover?path=' + encodeURIComponent(item.path)) : '',
            isNas: true
        }));
        applyMusicFiles(tracks);
    } catch (error) {
        console.error('加载 NAS 媒体库失败:', error);
    } finally {
        loading.value = false;
    }
};

// 选择文件夹
const selectFolder = async () => {`
	}
]);

if (failures > 0) {
	console.error(`patch-frontend: ${failures} edit(s) failed`);
	process.exit(1);
}
console.log('patch-frontend: all edits applied');
