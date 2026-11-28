import { x25519 } from "@noble/curves/ed25519.js";
import { hkdf } from "@noble/hashes/hkdf.js";
import { sha256 } from "@noble/hashes/sha2.js";
import { chacha20poly1305 } from "@noble/ciphers/chacha.js";
import { api, apiUrl } from "./client";

// Password-field envelope, the client half of the server's PasswordCrypto:
// ephemeral X25519 → HKDF-SHA256 → ChaCha20-Poly1305. The envelope protects
// the field against passive sniffing on plain HTTP; it is not a transport
// channel and makes no MITM claims.

const HKDF_INFO = "hdsl-web-password-v1";

interface PasswordKeyDescriptor {
  v: string;
  keyId: string;
  publicKey: string; // base64url, 32 bytes
}

function b64url(bytes: Uint8Array): string {
  let binary = "";
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function fromB64url(value: string): Uint8Array {
  const padded = value.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (value.length % 4)) % 4);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

const textEncoder = new TextEncoder();

async function fetchDescriptor(): Promise<PasswordKeyDescriptor> {
  const response = await fetch(apiUrl("/crypto/password-key"), { credentials: "same-origin" });
  if (!response.ok) throw new Error(`password key unavailable: ${response.status}`);
  return (await response.json()) as PasswordKeyDescriptor;
}

export interface PasswordEnvelope {
  v: string;
  keyId: string;
  clientPublicKey: string;
  nonce: string;
  ciphertext: string;
}

export async function encryptPassword(password: string): Promise<PasswordEnvelope> {
  const descriptor = await fetchDescriptor();
  const serverPublic = fromB64url(descriptor.publicKey);

  const clientPrivate = x25519.utils.randomSecretKey();
  const clientPublic = x25519.getPublicKey(clientPrivate);
  const shared = x25519.getSharedSecret(clientPrivate, serverPublic);

  const aad = textEncoder.encode(HKDF_INFO);
  const key = hkdf(sha256, shared, textEncoder.encode(descriptor.keyId), aad, 32);

  const nonce = new Uint8Array(12);
  crypto.getRandomValues(nonce);
  const ciphertext = chacha20poly1305(key, nonce, aad).encrypt(textEncoder.encode(password));

  // Wipe the agreement material; the envelope carries everything the server
  // needs to re-derive it.
  shared.fill(0);
  key.fill(0);

  return {
    v: descriptor.v,
    keyId: descriptor.keyId,
    clientPublicKey: b64url(clientPublic),
    nonce: b64url(nonce),
    ciphertext: b64url(ciphertext),
  };
}

