// Shared helpers for the seed and workload scripts.
import http from 'k6/http';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';

const JSON_HEADERS = { 'Content-Type': 'application/json' };

export function headers(token, extra) {
  const h = Object.assign({}, JSON_HEADERS, extra || {});
  if (token) h.Authorization = `Bearer ${token}`;
  return h;
}

export function pick(list) {
  return list[Math.floor(Math.random() * list.length)];
}

export function randInt(min, max) {
  return min + Math.floor(Math.random() * (max - min + 1));
}

// Seeded, deterministic pseudo-random sequence so every runtime gets the same catalog.
export function mulberry32(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

export function login(email, password) {
  const res = http.post(`${BASE_URL}/api/users/login`, JSON.stringify({ email, password }), { headers: headers() });
  if (res.status !== 200) {
    throw new Error(`login ${email} failed: ${res.status} ${res.body}`);
  }
  return res.json('accessToken');
}

export function mustStatus(res, expected, what) {
  if (res.status !== expected) {
    throw new Error(`${what} returned ${res.status}: ${String(res.body).slice(0, 300)}`);
  }
  return res;
}
