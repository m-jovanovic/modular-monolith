import { webcrypto } from 'node:crypto';
import { afterEach, expect, it, vi } from 'vitest';
import { beginSignIn, completeSignIn } from './oidc';

const authority = 'https://identity.example';
afterEach(() => { vi.unstubAllGlobals(); vi.unstubAllEnvs(); sessionStorage.clear(); });

it('uses the discovered authorization endpoint and a fresh S256 challenge for each sign-in', async () => {
  vi.stubGlobal('crypto', webcrypto);
  vi.stubEnv('VITE_OIDC_CLIENT_ID', 'registered-client');
  vi.stubEnv('VITE_OIDC_RESOURCE', 'https://api.example');
  vi.stubEnv('VITE_OIDC_SCOPE', 'openid profile orders');
  const discovery = vi.fn().mockImplementation(async () => Response.json({
    issuer: authority, authorization_endpoint: authority + '/hosted-login'
  }));
  vi.stubGlobal('fetch', discovery);
  const navigate = vi.fn<(url: string) => void>();
  await beginSignIn(authority, navigate);
  await beginSignIn(authority, navigate);
  const urls = navigate.mock.calls.map(([url]) => new URL(url));
  expect(urls[0].pathname).toBe('/hosted-login');
  expect(urls[0].searchParams.get('client_id')).toBe('registered-client');
  expect(urls[0].searchParams.get('code_challenge_method')).toBe('S256');
  expect(urls[0].searchParams.get('response_type')).toBe('code');
  expect(urls[0].searchParams.get('state')).toBeTruthy();
  expect(urls[0].searchParams.get('code_challenge')).not.toEqual(urls[1].searchParams.get('code_challenge'));
  expect(urls[0].searchParams.has('code_verifier')).toBe(false);
});

it('rejects a callback without a matching sign-in transaction', async () => {
  await expect(completeSignIn(authority, location.origin + '/?code=test&state=unknown')).rejects.toThrow();
});

const segment = (value: object) => Buffer.from(JSON.stringify(value)).toString('base64url');
const now = Math.floor(Date.now() / 1000);
const idToken = [
  segment({ alg: 'none' }),
  segment({ iss: authority, sub: 'user-1', aud: 'modular-monolith-web', iat: now, exp: now + 300 }),
  'signature'
].join('.');

/** Runs the whole code flow against a stubbed identity provider whose token endpoint answers `token`. */
async function signInWith(token: object) {
  vi.stubGlobal('crypto', webcrypto);
  const requests = vi.fn(async (input: RequestInfo | URL, _init?: RequestInit) =>
    Response.json(String(input).endsWith('/token')
      ? { token_type: 'Bearer', id_token: idToken, ...token }
      : { issuer: authority, authorization_endpoint: authority + '/hosted-login', token_endpoint: authority + '/token' }));
  vi.stubGlobal('fetch', requests);
  const navigate = vi.fn<(url: string) => void>();
  await beginSignIn(authority, navigate);
  const state = new URL(navigate.mock.calls[0][0]).searchParams.get('state');
  const callback = location.origin + '/?code=one-use&state=' + state;
  return { requests, callback, result: completeSignIn(authority, callback) };
}

it('exchanges the code with its PKCE verifier once and returns the access token', async () => {
  const { requests, callback, result } = await signInWith({ access_token: 'hosted-access' });
  await expect(result).resolves.toBe('hosted-access');
  const exchange = requests.mock.calls.find(([url]) => String(url).endsWith('/token'))!;
  const body = new URLSearchParams(String(exchange[1]?.body));
  expect(body.get('code')).toBe('one-use');
  expect(body.get('code_verifier')).toBeTruthy();
  // The transaction is spent: the same callback cannot sign in twice.
  await expect(completeSignIn(authority, callback)).rejects.toThrow();
});

it('refuses a token response without an access token', async () => {
  const { result } = await signInWith({});
  await expect(result).rejects.toThrow('The identity provider returned no access token.');
});
