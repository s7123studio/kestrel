export interface Env {
  DB: D1Database;
  RATE_KV: KVNamespace;
  HMAC_SECRET?: string;
  DAILY_SALT?: string;
  MIN_VERIFIED_PUBLIC?: string;
}

interface CompatPayload {
  device_model: string;
  soc_gpu: string;
  android_sdk: number;
  page_size: number;
  engine_tier: string;
  doctor_grade: string;
  avf_supported: boolean;
  turnip_active: boolean;
  app_version: string;
  install_hash: string;
  timestamp: number;
  nonce: string;
}

const ALLOWED_TIERS = new Set(['AVF', 'RootNS', 'UserspaceHW', 'Userspace']);
const ALLOWED_GRADES = new Set(['S', 'A', 'B', 'Blocked']);
const ALLOWED_PAGE_SIZES = new Set([4096, 16384, 65536]);

const MODEL_RE = /^[A-Za-z0-9 _.-]{3,48}$/;
const GPU_RE = /^[A-Za-z0-9 _./()+-]{2,64}$/;
const VER_RE = /^\d+\.\d+\.\d+(-[A-Za-z0-9.]+)?$/;
const HEX_RE = /^[a-f0-9]{16,64}$/i;

function corsHeaders(origin = '*'): HeadersInit {
  return {
    'Access-Control-Allow-Origin': origin,
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type, X-Kestrel-Signature',
    'Content-Type': 'application/json; charset=utf-8',
  };
}

async function sha256Hex(input: string): Promise<string> {
  const data = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest('SHA-256', data);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

async function hmacSha256Hex(secret: string, message: string): Promise<string> {
  const key = await crypto.subtle.importKey(
    'raw',
    new TextEncoder().encode(secret),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign'],
  );
  const sig = await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(message));
  return Array.from(new Uint8Array(sig))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

function timingSafeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function validatePayload(raw: unknown): { ok: true; data: CompatPayload } | { ok: false; error: string } {
  if (!raw || typeof raw !== 'object') return { ok: false, error: 'Invalid JSON body' };
  const p = raw as Record<string, unknown>;

  const device_model = typeof p.device_model === 'string' ? p.device_model.trim() : '';
  const soc_gpu = typeof p.soc_gpu === 'string' ? p.soc_gpu.trim() : '';
  const android_sdk = typeof p.android_sdk === 'number' ? Math.trunc(p.android_sdk) : -1;
  const page_size = typeof p.page_size === 'number' ? Math.trunc(p.page_size) : -1;
  const engine_tier = typeof p.engine_tier === 'string' ? p.engine_tier.trim() : '';
  const doctor_grade = typeof p.doctor_grade === 'string' ? p.doctor_grade.trim() : '';
  const avf_supported = Boolean(p.avf_supported);
  const turnip_active = Boolean(p.turnip_active);
  const app_version = typeof p.app_version === 'string' ? p.app_version.trim() : '';
  const install_hash = typeof p.install_hash === 'string' ? p.install_hash.trim() : '';
  const timestamp = typeof p.timestamp === 'number' ? Math.trunc(p.timestamp) : 0;
  const nonce = typeof p.nonce === 'string' ? p.nonce.trim() : '';

  if (!MODEL_RE.test(device_model)) return { ok: false, error: 'Invalid device_model' };
  if (!GPU_RE.test(soc_gpu)) return { ok: false, error: 'Invalid soc_gpu' };
  if (android_sdk < 33 || android_sdk > 42) return { ok: false, error: 'Invalid android_sdk' };
  if (!ALLOWED_PAGE_SIZES.has(page_size)) return { ok: false, error: 'Invalid page_size' };
  if (!ALLOWED_TIERS.has(engine_tier)) return { ok: false, error: 'Invalid engine_tier' };
  if (!ALLOWED_GRADES.has(doctor_grade)) return { ok: false, error: 'Invalid doctor_grade' };
  if (!VER_RE.test(app_version)) return { ok: false, error: 'Invalid app_version' };
  if (!HEX_RE.test(install_hash)) return { ok: false, error: 'Invalid install_hash' };
  if (!HEX_RE.test(nonce)) return { ok: false, error: 'Invalid nonce' };

  const nowSec = Math.floor(Date.now() / 1000);
  if (Math.abs(nowSec - timestamp) > 300) {
    return { ok: false, error: 'Timestamp outside +/-5m window' };
  }

  return {
    ok: true,
    data: {
      device_model,
      soc_gpu,
      android_sdk,
      page_size,
      engine_tier,
      doctor_grade,
      avf_supported,
      turnip_active,
      app_version,
      install_hash,
      timestamp,
      nonce,
    },
  };
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    // Public read endpoint for website `/devices` compatibility matrix
    if (request.method === 'GET' && url.pathname === '/v1/devices') {
      const minCount = Math.max(1, parseInt(env.MIN_VERIFIED_PUBLIC || '1', 10) || 1);
      const { results } = await env.DB.prepare(
        `SELECT device_model, soc_gpu, android_sdk, page_size, engine_tier, doctor_grade,
                avf_supported, turnip_active, app_version, verified_count, maintainer_verified, last_seen_at
         FROM compat_reports
         WHERE verified_count >= ? OR maintainer_verified = 1
         ORDER BY maintainer_verified DESC, verified_count DESC, last_seen_at DESC
         LIMIT 200`,
      )
        .bind(minCount)
        .all();

      return new Response(JSON.stringify({ ok: true, count: results.length, devices: results }), {
        status: 200,
        headers: {
          ...corsHeaders(),
          'Cache-Control': 'public, max-age=300',
        },
      });
    }

    if (request.method === 'POST' && url.pathname === '/v1/report') {
      // 1. Body size guard (prevent oversized payload spam)
      const contentLen = parseInt(request.headers.get('content-length') || '0', 10);
      if (contentLen > 2048) {
        return new Response(JSON.stringify({ ok: false, error: 'Payload too large' }), {
          status: 413,
          headers: corsHeaders(),
        });
      }

      const rawText = await request.text();
      if (rawText.length > 2048) {
        return new Response(JSON.stringify({ ok: false, error: 'Payload too large' }), {
          status: 413,
          headers: corsHeaders(),
        });
      }

      let parsed: unknown;
      try {
        parsed = JSON.parse(rawText);
      } catch {
        return new Response(JSON.stringify({ ok: false, error: 'Malformed JSON' }), {
          status: 400,
          headers: corsHeaders(),
        });
      }

      const check = validatePayload(parsed);
      if (!check.ok) {
        return new Response(JSON.stringify({ ok: false, error: check.error }), {
          status: 400,
          headers: corsHeaders(),
        });
      }
      const d = check.data;

      // 2. HMAC-SHA256 anti-spoof signature check (when HMAC_SECRET is configured)
      const secret = env.HMAC_SECRET || 'kestrel-v1-public-client-key';
      const sigHeader = (request.headers.get('X-Kestrel-Signature') || '').trim().toLowerCase();
      const canonical = `${d.device_model}|${d.android_sdk}|${d.engine_tier}|${d.app_version}|${d.timestamp}|${d.nonce}`;
      const expectedSig = await hmacSha256Hex(secret, canonical);
      if (!timingSafeEqual(sigHeader, expectedSig)) {
        return new Response(JSON.stringify({ ok: false, error: 'Invalid signature' }), {
          status: 401,
          headers: corsHeaders(),
        });
      }

      // 3. Nonce replay protection (6 minutes TTL)
      const nonceKey = `nonce:${d.nonce}`;
      if (await env.RATE_KV.get(nonceKey)) {
        return new Response(JSON.stringify({ ok: false, error: 'Replay detected' }), {
          status: 409,
          headers: corsHeaders(),
        });
      }

      // 4. Privacy-preserving salted IP hash rate limit (3/hour, 5/day; ZERO plaintext IP stored)
      const clientIp = request.headers.get('CF-Connecting-IP') || '0.0.0.0';
      const today = new Date().toISOString().slice(0, 10);
      const hourBucket = new Date().toISOString().slice(0, 13);
      const salt = env.DAILY_SALT || 'kestrel-salt-v1';
      const ipHash = await sha256Hex(`${clientIp}|${today}|${salt}`);

      const hourKey = `rl:h:${hourBucket}:${ipHash}`;
      const dayKey = `rl:d:${today}:${ipHash}`;
      const hourCount = parseInt((await env.RATE_KV.get(hourKey)) || '0', 10);
      const dayCount = parseInt((await env.RATE_KV.get(dayKey)) || '0', 10);
      if (hourCount >= 3 || dayCount >= 5) {
        return new Response(JSON.stringify({ ok: false, error: 'Rate limit exceeded' }), {
          status: 429,
          headers: corsHeaders(),
        });
      }

      await Promise.all([
        env.RATE_KV.put(nonceKey, '1', { expirationTtl: 360 }),
        env.RATE_KV.put(hourKey, String(hourCount + 1), { expirationTtl: 3600 }),
        env.RATE_KV.put(dayKey, String(dayCount + 1), { expirationTtl: 86400 }),
      ]);

      // 5. Dimension uniqueness UPSERT + per-version anonymous vote dedup
      const nowIso = new Date().toISOString();
      const dedupHash = await sha256Hex(`${d.install_hash}|${d.app_version}|${d.engine_tier}`);
      const existingVote = await env.DB.prepare('SELECT dedup_hash FROM vote_dedup WHERE dedup_hash = ?')
        .bind(dedupHash)
        .first();

      if (existingVote) {
        // Already contributed for this (install, app_version, engine_tier) — silently refresh timestamp without inflating count
        await env.DB.prepare(
          `UPDATE compat_reports SET last_seen_at = ? WHERE device_model = ? AND android_sdk = ? AND engine_tier = ? AND app_version = ?`,
        )
          .bind(nowIso, d.device_model, d.android_sdk, d.engine_tier, d.app_version)
          .run();
        return new Response(JSON.stringify({ ok: true, deduplicated: true }), {
          status: 200,
          headers: corsHeaders(),
        });
      }

      await env.DB.batch([
        env.DB.prepare('INSERT INTO vote_dedup (dedup_hash, created_at) VALUES (?, ?)').bind(dedupHash, nowIso),
        env.DB.prepare(
          `INSERT INTO compat_reports
            (device_model, soc_gpu, android_sdk, page_size, engine_tier, doctor_grade,
             avf_supported, turnip_active, app_version, verified_count, first_seen_at, last_seen_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
           ON CONFLICT(device_model, android_sdk, engine_tier, app_version) DO UPDATE SET
             soc_gpu = excluded.soc_gpu,
             doctor_grade = excluded.doctor_grade,
             avf_supported = excluded.avf_supported,
             turnip_active = excluded.turnip_active,
             verified_count = compat_reports.verified_count + 1,
             last_seen_at = excluded.last_seen_at`,
        ).bind(
          d.device_model,
          d.soc_gpu,
          d.android_sdk,
          d.page_size,
          d.engine_tier,
          d.doctor_grade,
          d.avf_supported ? 1 : 0,
          d.turnip_active ? 1 : 0,
          d.app_version,
          nowIso,
          nowIso,
        ),
      ]);

      return new Response(JSON.stringify({ ok: true, deduplicated: false }), {
        status: 200,
        headers: corsHeaders(),
      });
    }

    return new Response(JSON.stringify({ ok: false, error: 'Not found' }), {
      status: 404,
      headers: corsHeaders(),
    });
  },
};
