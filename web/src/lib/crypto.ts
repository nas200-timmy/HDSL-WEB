// Client side of the panel's two crypto envelopes, both mirroring
// org.jackhuang.hmcl.web.crypto:
//
// - PasswordCrypto (v1): ephemeral X25519 → HKDF-SHA256(salt=keyId,
//   info="hdsl-web-password-v1") → ChaCha20-Poly1305 with the info as AAD.
//   One-shot, for password fields over plain HTTP. The server also accepts a
//   bare string, but the envelope is what the panel sends.
// - ChatCryptoService: ephemeral X25519 → HKDF-SHA256(salt=channelId,
//   info="hdsl-web-chat-v1") → 64 bytes split into c2s/s2c keys →
//   ChaCha20-Poly1305 envelopes {v,n,ct} (base64url, no padding).

import { x25519 } from "@noble/curves/ed25519";
import { chacha20poly1305 } from "@noble/ciphers/chacha";
import { hkdf } from "@noble/hashes/hkdf";
import { sha256 } from "@noble/hashes/sha2";
import { randomBytes } from "@noble/hashes/utils";
import { api } from "./http";

const PASSWORD_INFO = "hdsl-web-password-v1";
const CHAT_INFO = "hdsl-web-chat-v1";

function b64url(bytes: Uint8Array): string {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function unb64url(value: string): Uint8Array {
  const padded = value.replace(/-/g, "+").replace(/_/g, "/");
  const binary = atob(padded + "=".repeat((4 - (padded.length % 4)) % 4));
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();

// ------------------------------------------------------------ password ----

interface PasswordKeyDescriptor {
  v: string;
  keyId: string;
  publicKey: string;
}

let cachedKey: PasswordKeyDescriptor | null = null;

async function passwordKey(force = false): Promise<PasswordKeyDescriptor> {
  if (!cachedKey || force) {
    cachedKey = await api.get<PasswordKeyDescriptor>("api/crypto/password-key");
  }
  return cachedKey;
}

/// Wraps a password into the v1 envelope the server's PasswordCrypto.decode
/// expects. Falls back to the plain string when WebCrypto-grade randomness or
/// the descriptor is unavailable — the server accepts both.
export async function sealPassword(password: string): Promise<unknown> {
  try {
    const descriptor = await passwordKey();
    const clientPrivate = randomBytes(32);
    const clientPublic = x25519.getPublicKey(clientPrivate);
    const shared = x25519.getSharedSecret(clientPrivate, unb64url(descriptor.publicKey));
    const key = hkdf(sha256, shared, textEncoder.encode(descriptor.keyId),
      textEncoder.encode(PASSWORD_INFO), 32);
    const nonce = randomBytes(12);
    const cipher = chacha20poly1305(key, nonce, textEncoder.encode(PASSWORD_INFO));
    const ciphertext = cipher.encrypt(textEncoder.encode(password));
    return {
      v: descriptor.v,
      keyId: descriptor.keyId,
      clientPublicKey: b64url(clientPublic),
      nonce: b64url(nonce),
      ciphertext: b64url(ciphertext),
    };
  } catch {
    return password;
  }
}

// ---------------------------------------------------------------- chat ----

/// A bound chat channel: REST bodies carry the envelope plus the `X-HDSL-Chat`
/// header; `chat`/`chat:<id>` WebSocket frames arrive as `{"type":"enc",...}`.
export class ChatChannel {
  readonly channelId: string;
  readonly expiresAt: string;
  private readonly c2s: Uint8Array;
  private readonly s2c: Uint8Array;

  private constructor(channelId: string, expiresAt: string, c2s: Uint8Array, s2c: Uint8Array) {
    this.channelId = channelId;
    this.expiresAt = expiresAt;
    this.c2s = c2s;
    this.s2c = s2c;
  }

  static async open(): Promise<ChatChannel> {
    const clientPrivate = randomBytes(32);
    const clientPublic = x25519.getPublicKey(clientPrivate);
    const answer = await api.post<{
      channelId: string;
      serverPublicKey: string;
      expiresAt: string;
    }>("api/crypto/chat-key", { clientPublicKey: b64url(clientPublic) });
    const shared = x25519.getSharedSecret(clientPrivate, unb64url(answer.serverPublicKey));
    const keys = hkdf(sha256, shared, textEncoder.encode(answer.channelId),
      textEncoder.encode(CHAT_INFO), 64);
    return new ChatChannel(answer.channelId, answer.expiresAt, keys.slice(0, 32), keys.slice(32, 64));
  }

  encrypt(plaintext: string): { v: string; n: string; ct: string } {
    const nonce = randomBytes(12);
    const cipher = chacha20poly1305(this.c2s, nonce, textEncoder.encode(CHAT_INFO));
    return {
      v: "1",
      n: b64url(nonce),
      ct: b64url(cipher.encrypt(textEncoder.encode(plaintext))),
    };
  }

  decrypt(envelope: { n?: string; ct?: string }): string {
    if (typeof envelope.n !== "string" || typeof envelope.ct !== "string") {
      throw new Error("malformed chat envelope");
    }
    const cipher = chacha20poly1305(this.s2c, unb64url(envelope.n), textEncoder.encode(CHAT_INFO));
    return textDecoder.decode(cipher.decrypt(unb64url(envelope.ct)));
  }
}
