#!/usr/bin/env node
// MoeKoe Music web server — HDSL-web patch overlay.
//
// This file replaces the upstream `docker/app.js` at install time. It keeps
// the upstream shape (static `dist/`, `/api` proxied to the embedded
// kugoumusicapi service) and adds what the panel needs:
//
//   - every port comes from the environment, so several instances coexist:
//       MOEKOE_PORT      this server (default 8080)
//       MOEKOE_API_PORT  the kugoumusicapi service (default 6521)
//   - MEDIA_ROOT: the panel's media root. When set and present, the server
//     gains a small NAS music library on top of the upstream app:
//       GET /library/available   → { available: true }
//       GET /library/scan        → tags of every audio file under MEDIA_ROOT
//       GET /library/cover?path= → a track's embedded cover art
//       /media/*                 → the files themselves (Range supported, so
//                                  seeking works in the <audio> element)
//     The frontend patch adds a "NAS 媒体库" source that lists these tracks
//     and plays them by URL; nothing is copied or transcoded.
//
// The library never writes to MEDIA_ROOT and never leaves it: every path is
// resolved against the root and rejected when it escapes.

import express from 'express';
import { createProxyMiddleware } from 'http-proxy-middleware';
import path from 'node:path';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import packageJson from './package.json' with { type: 'json' };

const { name, version } = packageJson;

const PORT = Number(process.env.MOEKOE_PORT || 8080);
const API_PORT = Number(process.env.MOEKOE_API_PORT || 6521);
const MEDIA_ROOT = (process.env.MEDIA_ROOT || '').trim();

// The panel launches this file as `node docker/app.js` with the instance
// workspace as cwd, so a bare 'dist' would resolve against the wrong tree.
// Anchor every path at this file instead: upstream's image copies app.js
// beside dist/, the panel keeps it inside docker/ — support both.
const HERE = path.dirname(fileURLToPath(import.meta.url));
const DIST = [path.join(HERE, 'dist'), path.resolve(HERE, '..', 'dist')]
	.find((candidate) => fs.existsSync(path.join(candidate, 'index.html')));

// kugoumusicapi reads PORT from the environment when startService() runs.
// Set it before the module is even imported, so the service can never claim
// this server's own port.
process.env.PORT = String(API_PORT);
const { startService } = await import('kugoumusicapi');

const app = express();

if (Number(process.env.set_custom_headers || 1) !== 0) app.use((req, res, next) => {
	res.set({
		Server: `${name}/${version}`,
		'X-Powered-By': name
	});
	next();
});

if (DIST) {
	app.use(express.static(DIST));
} else {
	console.warn('[moekoe] web app not found beside the server (dist/index.html missing)');
}

// 酷狗接口返回的图床/资源链接是 http://（imge.kugou.com 等）。HTTPS 页面加载
// 它们会被浏览器按混合内容处理——地址栏亮「不安全」，媒体请求可能被拦。酷狗
// CDN 支持 TLS，这里把 JSON 响应里的 *.kugou.com 链接统一升级成 https。
const KUGOU_HTTP = /http:\/\/((?:[a-z0-9-]+\.)*kugou\.com)/gi;

app.use('/api', createProxyMiddleware({
	target: `http://127.0.0.1:${API_PORT}`,
	selfHandleResponse: true,
	on: {
		proxyReq: (proxyReq) => {
			// 要按文本改写响应，就不能让上游压缩它。
			proxyReq.removeHeader('accept-encoding');
		},
		proxyRes: (proxyRes, req, res) => {
			res.statusCode = proxyRes.statusCode || 502;
			for (const [name, value] of Object.entries(proxyRes.headers)) {
				const lower = name.toLowerCase();
				if (['transfer-encoding', 'connection', 'content-length', 'content-encoding'].includes(lower)) continue;
				res.setHeader(name, value);
			}
			const type = String(proxyRes.headers['content-type'] || '');
			if (!type.includes('json')) {
				// 非 JSON（流式内容）原样透传。
				proxyRes.pipe(res);
				return;
			}
			const chunks = [];
			proxyRes.on('data', (chunk) => chunks.push(chunk));
			proxyRes.on('end', () => {
				const body = Buffer.concat(chunks).toString('utf8').replace(KUGOU_HTTP, 'https://$1');
				res.setHeader('content-length', Buffer.byteLength(body));
				res.end(body);
			});
			proxyRes.on('error', () => {
				try { res.end(); } catch { /* 客户端已断开 */ }
			});
		},
		error: (error, req, res) => {
			console.warn(`[api] upstream error: ${error.message}`);
			if (!res.headersSent) res.status(502).json({ error: 'kugou api unavailable' });
			else try { res.end(); } catch { /* ignore */ }
		}
	}
}));

// ---------------------------------------------------------------------------
// NAS library (HDSL patch)
// ---------------------------------------------------------------------------

const AUDIO_EXTENSIONS = new Set([
	'.mp3', '.flac', '.ogg', '.opus', '.m4a', '.aac',
	'.wav', '.wma', '.ape', '.aiff', '.aif'
]);

const mediaRoot = () => {
	if (!MEDIA_ROOT) return null;
	try {
		const resolved = path.resolve(MEDIA_ROOT);
		return fs.statSync(resolved).isDirectory() ? resolved : null;
	} catch {
		return null;
	}
};

/// Resolve a client-supplied relative path inside the root; null on escape.
const insideRoot = (root, relative) => {
	const resolved = path.resolve(root, String(relative || ''));
	return resolved === root || resolved.startsWith(root + path.sep) ? resolved : null;
};

const toPosix = (value) => value.split(path.sep).join('/');

/// tag metadata cache: path → { mtimeMs, size, meta }. Process-lifetime only;
/// a rescan re-reads just the files whose mtime/size changed.
const metaCache = new Map();

const parseTrack = async (musicMetadata, root, absolute) => {
	const stat = await fsp.stat(absolute);
	const cached = metaCache.get(absolute);
	if (cached && cached.mtimeMs === stat.mtimeMs && cached.size === stat.size) {
		return cached.meta;
	}
	const metadata = await musicMetadata.parseFile(absolute, { duration: true });
	const common = metadata.common || {};
	const meta = {
		title: common.title || '',
		artist: common.artist || (common.artists && common.artists[0]) || '',
		album: common.album || '',
		duration: Math.round(metadata.format?.duration || 0),
		hasCover: Boolean(common.picture && common.picture.length > 0)
	};
	metaCache.set(absolute, { mtimeMs: stat.mtimeMs, size: stat.size, meta });
	return meta;
};

const walkAudioFiles = async (root) => {
	const found = [];
	const stack = [''];
	while (stack.length > 0) {
		const relativeDir = stack.pop();
		const absoluteDir = path.join(root, relativeDir);
		let entries;
		try {
			entries = await fsp.readdir(absoluteDir, { withFileTypes: true });
		} catch {
			continue;
		}
		for (const entry of entries) {
			if (entry.name.startsWith('.')) continue;
			const relative = relativeDir ? path.join(relativeDir, entry.name) : entry.name;
			if (entry.isDirectory()) {
				if (entry.name !== 'node_modules') stack.push(relative);
				continue;
			}
			if (!entry.isFile()) continue;
			if (AUDIO_EXTENSIONS.has(path.extname(entry.name).toLowerCase())) {
				found.push(relative);
			}
		}
	}
	found.sort((a, b) => a.localeCompare(b, 'zh-Hans-CN'));
	return found;
};

const libraryEnabled = (res) => {
	const root = mediaRoot();
	if (root) return root;
	res.status(404).json({ available: false, error: 'MEDIA_ROOT is not configured' });
	return null;
};

app.get('/library/available', (req, res) => {
	res.json({ available: mediaRoot() !== null });
});

app.get('/library/scan', async (req, res) => {
	const root = libraryEnabled(res);
	if (!root) return;
	const started = Date.now();
	try {
		const musicMetadata = await import('music-metadata');
		const files = await walkAudioFiles(root);
		const tracks = [];
		// A small pool: parseFile is I/O-bound, but hundreds of concurrent file
		// handles help nobody.
		const queue = [...files];
		const workers = Array.from({ length: 4 }, async () => {
			while (queue.length > 0) {
				const relative = queue.shift();
				if (relative === undefined) return;
				const absolute = path.join(root, relative);
				try {
					const stat = await fsp.stat(absolute);
					const meta = await parseTrack(musicMetadata, root, absolute);
					tracks.push({
						path: toPosix(relative),
						file: path.basename(relative),
						size: stat.size,
						...meta
					});
				} catch (error) {
					console.warn(`[library] skipping ${relative}: ${error.message}`);
				}
			}
		});
		await Promise.all(workers);
		tracks.sort((a, b) => a.path.localeCompare(b.path, 'zh-Hans-CN'));
		res.json({ tracks, tookMs: Date.now() - started });
	} catch (error) {
		res.status(500).json({ error: String(error.message || error) });
	}
});

app.get('/library/cover', async (req, res) => {
	const root = libraryEnabled(res);
	if (!root) return;
	const absolute = insideRoot(root, req.query.path);
	if (!absolute || !AUDIO_EXTENSIONS.has(path.extname(absolute).toLowerCase())) {
		res.status(400).json({ error: 'invalid path' });
		return;
	}
	try {
		const musicMetadata = await import('music-metadata');
		const metadata = await musicMetadata.parseFile(absolute);
		const picture = metadata.common?.picture?.[0];
		if (!picture) {
			res.status(404).json({ error: 'no cover' });
			return;
		}
		res.set({
			'Content-Type': picture.format || 'image/jpeg',
			'Cache-Control': 'private, max-age=3600'
		});
		res.send(Buffer.from(picture.data));
	} catch (error) {
		res.status(404).json({ error: String(error.message || error) });
	}
});

const root = mediaRoot();
if (root) {
	// express.static answers Range requests (206), so the <audio> element can
	// seek without downloading the whole track first.
	app.use('/media', express.static(root, { index: false, fallthrough: true }));
	console.log(`[library] serving NAS media root ${root}`);
} else if (MEDIA_ROOT) {
	console.warn(`[library] MEDIA_ROOT ${MEDIA_ROOT} is not a directory; library disabled`);
}

app.use((req, res) => {
	res.status(403).send({ status: 403, message: 'Forbidden' });
	return;
});

startService().then(() => {
	app.listen(PORT, '127.0.0.1', () => {
		// The panel's readiness probe matches this exact line (BrandRuntime).
		console.log(`MoeKoe Music ready @ http://127.0.0.1:${PORT}`);
	});
}).catch(e => { throw e; });

process.once('uncaughtException', e => {
	console.error('(XwX) Oops, a fatal error occurred. process will be close\n', e);
	process.exit(1);
});

process.on('SIGINT', () => {
	console.log('(u.u) See you next time');
	process.exit(0);
});
