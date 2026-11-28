// ---------------------------------------------------------------------------
// Chat channel crypto (ChatCryptoService on the backend): X25519 ECDH plus
// HKDF-SHA256(shared, salt=channelId, info="hdsl-web-chat-v1") → 64 bytes,
// c2s = first 32, s2c = last 32. Frames are ChaCha20-Poly1305 envelopes
// {"v":"1","n":<b64url>,"ct":<b64url>} with AAD = "hdsl-web-chat-v1".
// Only chat topics on /ws are enveloped; REST /api/chat/* stays plain JSON.
// ---------------------------------------------------------------------------

import { x25519 } from "@noble/curves/ed25519.js";
import { hkdf } from "@noble/hashes/hkdf.js";
import { sha256 } from "@noble/hashes/sha2.js";
import { chacha20poly1305 } from "@noble/ciphers/chacha.js";
import { api } from "./api";

const INFO = new TextEncoder().encode("hdsl-web-chat-v1");

export interface ChatChannel {
  id: string;
  s2c: Uint8Array;
  expiresAt?: string;
}

function b64url(bytes: Uint8Array): string {
  let binary = "";
  bytes.forEach((byte) => {
    binary += String.fromCharCode(byte);
  });
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function unb64url(text: string): Uint8Array {
  const base = text.replace(/-/g, "+").replace(/_/g, "/");
  const padded = base + "=".repeat((4 - (base.length % 4)) % 4);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

export async function openChatChannel(): Promise<ChatChannel> {
  const clientPrivate = x25519.utils.randomPrivateKey();
  const clientPublic = x25519.getPublicKey(clientPrivate);
  const descriptor = await api<{ channelId: string; serverPublicKey: string; expiresAt?: string }>(
    "/api/crypto/chat-key",
    { body: { clientPublicKey: b64url(clientPublic) } },
  );
  const shared = x25519.getSharedSecret(clientPrivate, unb64url(descriptor.serverPublicKey));
  const keys = hkdf(sha256, shared, new TextEncoder().encode(descriptor.channelId), INFO, 64);
  return { id: descriptor.channelId, s2c: keys.slice(32, 64), expiresAt: descriptor.expiresAt };
}

export function decryptEnvelope(channel: ChatChannel, envelope: { n?: string; ct?: string }): unknown {
  const nonce = unb64url(envelope.n ?? "");
  const ciphertext = unb64url(envelope.ct ?? "");
  const plaintext = chacha20poly1305(channel.s2c, nonce, INFO).decrypt(ciphertext);
  return JSON.parse(new TextDecoder().decode(plaintext));
}
