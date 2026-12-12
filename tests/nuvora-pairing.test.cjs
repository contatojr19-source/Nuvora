'use strict';
/**
 * Testes do pareamento por QR (Fase 3, opcional e extra) contra o mock Node
 * (tests/dashboard-mock/nuvora.cjs), no padrão do tests/nuvora-api.test.cjs:
 * só built-ins do Node, um servidor novo por teste (o estado do mock é em
 * memória e o rate limiting é por servidor). Cobre: criação (admin), validação,
 * uso único, expirado, inválido, rate limit e o render da página pair
 * (no padrão do tests/nuvora-web.test.cjs: o script roda num contexto vm).
 */
const {test} = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');

const PAIR = 'app/src/main/assets/nuvora/pair.html';

async function fixture(t) {
  const logs = [];
  const server = createMockServer({log: s => logs.push(s), delayMs: 15, jobStepMs: 1});
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(() => { server.closeAllConnections(); server.close(); });
  const api = async (path, {method = 'GET', body, headers = {}, cookie, bearer, csrf = true} = {}) => {
    const h = {...headers};
    if (csrf) h['X-Homedroid-Request'] = '1';
    if (cookie) h.Cookie = cookie;
    if (bearer) h.Authorization = `Bearer ${bearer}`;
    if (body !== undefined) h['Content-Type'] = 'application/json';
    const res = await fetch(base + path, {method, headers: h, body: body === undefined ? undefined : JSON.stringify(body)});
    const text = await res.text();
    let data = null;
    try { data = JSON.parse(text); } catch { /* sem corpo */ }
    return {status: res.status, data, text, headers: res.headers};
  };
  const sessionCookie = res => {
    const cookies = res.headers.getSetCookie?.() || [];
    const found = cookies.find(c => c.startsWith('nuvora_session='));
    return found ? found.split(';')[0] : null;
  };
  async function setupAdmin() {
    const setup = await api('/api/nuvora/setup', {method: 'POST', body: {
      name: 'Zé Admin', email: 'admin@nuvora.local', password: 'admin-password-123',
      confirmPassword: 'admin-password-123', hdRoot: '1234-ABCD',
    }});
    assert.equal(setup.status, 201, JSON.stringify(setup.data));
    const login = await api('/api/nuvora/login', {method: 'POST', body: {email: 'admin@nuvora.local', password: 'admin-password-123'}});
    assert.equal(login.status, 200, JSON.stringify(login.data));
    return {adminId: setup.data.userId, cookie: sessionCookie(login), user: login.data.user};
  }
  async function inviteMember(adminCookie, {email = 'member@nuvora.local'} = {}) {
    const invite = await api('/api/nuvora/invites', {method: 'POST', body: {email}, cookie: adminCookie});
    assert.equal(invite.status, 201, JSON.stringify(invite.data));
    const token = new URL(invite.data.link, base).searchParams.get('token');
    const accept = await api(`/api/nuvora/invites/${invite.data.id}/accept`, {method: 'POST', body: {token, name: 'Membro', password: 'member-password-123'}});
    assert.equal(accept.status, 201, JSON.stringify(accept.data));
    return {memberId: accept.data.userId, cookie: sessionCookie(accept)};
  }
  async function createPairing(cookie) {
    const res = await api('/api/nuvora/pairing', {method: 'POST', cookie});
    assert.equal(res.status, 201, JSON.stringify(res.data));
    return res.data;
  }
  return {base, server, api, sessionCookie, setupAdmin, inviteMember, createPairing, logs};
}

test('pairing create returns a one-time token with the server url and a 15 minute expiry', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const before = Date.now();
  const data = await f.createPairing(cookie);
  assert.match(data.token, /^[0-9a-f]{64}$/);
  assert.equal(data.url, f.base, 'the url is the server address as seen in the request (Host header)');
  assert.ok(data.expiresAt > before + 14 * 60 * 1000, `expiresAt ${data.expiresAt} is too soon`);
  assert.ok(data.expiresAt < before + 16 * 60 * 1000, `expiresAt ${data.expiresAt} is too late`);
  // Dois códigos seguidos são diferentes (nada de token fixo).
  const second = await f.createPairing(cookie);
  assert.notEqual(second.token, data.token);
});

test('pairing create requires an admin session', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  assert.equal((await f.api('/api/nuvora/pairing', {method: 'POST'})).status, 401);
  const asMember = await f.api('/api/nuvora/pairing', {method: 'POST', cookie: member.cookie});
  assert.equal(asMember.status, 403);
  assert.equal(asMember.data.code, 'FORBIDDEN');
});

test('pairing validate returns the server and consumes the token (single use)', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const {token} = await f.createPairing(cookie);
  // GET público: passa sem o header CSRF, como o status.
  const ok = await f.api(`/api/nuvora/pairing/${token}`, {csrf: false});
  assert.equal(ok.status, 200);
  assert.deepEqual(ok.data, {ok: true, serverName: 'Mock TV Box', setupDone: true});
  const again = await f.api(`/api/nuvora/pairing/${token}`);
  assert.equal(again.status, 400);
  assert.equal(again.data.code, 'INVALID_PAIRING');
});

test('expired, invalid and malformed tokens are the same generic 400', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const {token} = await f.createPairing(cookie);
  f.server.nuvora.state.pairings[0].expiresAt = Date.now() - 1;
  const expired = await f.api(`/api/nuvora/pairing/${token}`);
  assert.equal(expired.status, 400);
  assert.equal(expired.data.code, 'INVALID_PAIRING');
  // Expirado e consumido: a segunda tentativa continua 400.
  assert.equal((await f.api(`/api/nuvora/pairing/${token}`)).status, 400);
  const random = await f.api(`/api/nuvora/pairing/${crypto.randomBytes(32).toString('hex')}`);
  assert.equal(random.status, 400);
  const malformed = await f.api('/api/nuvora/pairing/xyz');
  assert.equal(malformed.status, 400);
  assert.deepEqual(
    {error: random.data.error, code: random.data.code},
    {error: expired.data.error, code: expired.data.code},
    'invalid and expired must be indistinguishable',
  );
  assert.deepEqual(
    {error: malformed.data.error, code: malformed.data.code},
    {error: expired.data.error, code: expired.data.code},
  );
});

test('repeated invalid pairing tokens are rate limited with 429 and Retry-After', async t => {
  const f = await fixture(t);
  await f.setupAdmin();
  for (let i = 0; i < 5; i++) {
    const attempt = await f.api(`/api/nuvora/pairing/${crypto.randomBytes(32).toString('hex')}`);
    assert.equal(attempt.status, 400, `attempt ${i + 1}`);
  }
  const limited = await f.api(`/api/nuvora/pairing/${crypto.randomBytes(32).toString('hex')}`);
  assert.equal(limited.status, 429);
  assert.equal(limited.data.code, 'RATE_LIMITED');
  assert.equal(typeof limited.data.retryAfter, 'number');
  assert.ok(limited.data.retryAfter > 0);
  assert.equal(limited.headers.get('retry-after'), String(limited.data.retryAfter));
});

// --- página /nuvora/pair (render via vm, no padrão do nuvora-web.test.cjs) -------

function readScripts(path) {
  const html = fs.readFileSync(path, 'utf8');
  const scripts = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m => m[1]);
  assert.ok(scripts.length > 0, `${path} must have inline scripts`);
  return {html, scripts};
}
const pair = readScripts(PAIR);

/** Elemento DOM falso: só o que a página usa. */
function makeElement() {
  return {
    value: '', textContent: '', innerHTML: '', hidden: true, disabled: false,
    dataset: {}, listeners: {},
    addEventListener(name, fn) { this.listeners[name] = fn; },
  };
}
function makeDocument() {
  const elements = new Map();
  const doc = {
    documentElement: {lang: ''},
    elements,
    getElementById(id) {
      if (!elements.has(id)) elements.set(id, makeElement());
      return elements.get(id);
    },
    querySelectorAll() { return []; },
    addEventListener(name, fn) { doc.listeners[name] = fn; },
    listeners: {},
  };
  return doc;
}
function makeResponse(status, body) {
  return {ok: status >= 200 && status < 300, status, json: async () => body};
}
/** Roda os scripts da página (biblioteca QR + app) num contexto vm e dispara o DOMContentLoaded. */
function runPage({language = 'en-US', fetchImpl = async () => makeResponse(200, {})} = {}) {
  const calls = [];
  const document = makeDocument();
  const ctx = vm.createContext({
    document,
    navigator: {language},
    fetch: async (path, options) => { calls.push({path, options}); return fetchImpl(path, options, calls); },
  });
  for (const script of pair.scripts) vm.runInContext(script, ctx);
  assert.equal(typeof document.listeners.DOMContentLoaded, 'function', 'page must init on DOMContentLoaded');
  document.listeners.DOMContentLoaded();
  return {ctx, calls, document, el: id => document.getElementById(id)};
}
const flush = async () => { await new Promise(r => setImmediate(r)); await new Promise(r => setImmediate(r)); };
const headerOf = call => call.options.headers['X-Homedroid-Request'];

test('pair page is a single file with the vendored QR encoder and no token storage', () => {
  assert.match(pair.scripts[0], /QR Code Generator for JavaScript/, 'the QR encoder must be vendored inline');
  assert.match(pair.scripts[0], /MIT license/, 'the encoder license header must be preserved');
  assert.doesNotMatch(pair.html.replace(/<script>[\s\S]*?<\/script>/g, ''), /<script[^>]+src=|<link[^>]+href=|<img[^>]+src=/, 'no external resources outside the scripts');
  assert.doesNotMatch(pair.html, /localStorage|sessionStorage/, 'no token in browser storage');
  assert.match(pair.scripts[1], /\/api\/nuvora\/pairing/, 'the page requests a token from the API');
  assert.doesNotMatch(pair.scripts[1], /nuvora:\/\/pair\?u=[^'"]*192\.168/, 'no token or address is embedded in the page');
});

test('pair catalogue has the same keys in English and PT-BR, and PT-BR is translated', () => {
  assert.match(pair.html, /<html lang="pt-BR">/, 'the static markup defaults to PT-BR');
  const ctx = vm.createContext({document: makeDocument(), navigator: {language: 'en-US'}, fetch: async () => makeResponse(200, {})});
  vm.runInContext(pair.scripts[1], ctx);
  const catalogue = vm.runInContext('STR', ctx);
  assert.deepEqual(Object.keys(catalogue).sort(), ['en', 'pt-BR']);
  assert.deepEqual(Object.keys(catalogue['pt-BR']).sort(), Object.keys(catalogue.en).sort(), 'pt-BR keys must match English');
  for (const [key, value] of Object.entries(catalogue.en)) {
    assert.equal(typeof value, 'string', `en.${key} must be a string`);
    assert.ok(value.trim().length > 0, `en.${key} is empty`);
    assert.ok(catalogue['pt-BR'][key].trim().length > 0, `pt-BR.${key} is empty`);
  }
  const translated = Object.keys(catalogue.en).filter(k => catalogue['pt-BR'][k] !== catalogue.en[k]);
  assert.ok(translated.length >= Math.floor(Object.keys(catalogue.en).length / 2), 'most PT-BR strings must differ from English');
});

test('pair page requests a token on load and renders the QR with the address, token and expiry', async t => {
  const token = crypto.randomBytes(32).toString('hex');
  const expiresAt = Date.now() + 15 * 60 * 1000;
  const url = 'http://192.168.0.10:8800';
  const page = runPage({fetchImpl: async path => makeResponse(201, path === '/api/nuvora/pairing' ? {token, expiresAt, url} : {})});
  await flush();
  assert.equal(page.calls.length, 1);
  assert.equal(page.calls[0].path, '/api/nuvora/pairing');
  assert.equal(page.calls[0].options.method, 'POST');
  assert.equal(headerOf(page.calls[0]), '1');
  assert.equal(page.el('pairBody').hidden, false);
  assert.equal(page.el('pairError').hidden, true);
  assert.match(page.el('qrBox').innerHTML, /<svg[^>]*>/, 'the QR is drawn as inline SVG');
  assert.match(page.el('qrBox').innerHTML, /<rect|<path/, 'the QR has modules');
  // O <title> do SVG carrega o payload (o & vira &amp; no XML).
  assert.match(
    page.el('qrBox').innerHTML,
    new RegExp(`nuvora://pair\\?u=${encodeURIComponent(url).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}&amp;t=${token}`),
    'the QR payload carries the server address and the token',
  );
  assert.equal(page.el('serverUrl').textContent, url);
  assert.equal(page.el('pairToken').textContent, token);
  assert.match(page.el('expiresText').textContent, new RegExp(String(new Date(expiresAt).getFullYear())));
  // Gerar um novo código pede outro token.
  page.calls.length = 0;
  await page.el('refreshBtn').listeners.click();
  assert.equal(page.calls.length, 1);
  assert.equal(page.calls[0].path, '/api/nuvora/pairing');
});

test('pair page shows the admin error when the pairing call is rejected', async t => {
  const page = runPage({fetchImpl: async () => makeResponse(401, {error: 'faça login primeiro', code: 'UNAUTHORIZED'})});
  await flush();
  assert.equal(page.calls.length, 1);
  assert.equal(page.el('pairBody').hidden, true);
  assert.equal(page.el('pairError').hidden, false);
  assert.match(page.el('pairError').textContent, /admin/);
});

test('pair page is served by the mock at /nuvora/pair and /nuvora/pair.html', async t => {
  const f = await fixture(t);
  await f.setupAdmin();
  for (const path of ['/nuvora/pair', '/nuvora/pair.html']) {
    const res = await fetch(`${f.base}${path}`);
    assert.equal(res.status, 200, path);
    assert.match(await res.text(), /Parear um celular/);
  }
  assert.equal((await fetch(`${f.base}/nuvora/outra.html`)).status, 404);
});
