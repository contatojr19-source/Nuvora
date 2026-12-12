'use strict';
/**
 * Testes do esqueleto web da família (M7): setup.html + login.html.
 * Só built-ins do Node (node:test, node:assert/strict, node:vm), modelado no
 * tests/dashboard-redesign.test.cjs: o <script> de cada página roda num
 * contexto vm com document/fetch falsos.
 */
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const SETUP = 'app/src/main/assets/nuvora/setup.html';
const LOGIN = 'app/src/main/assets/nuvora/login.html';

function readPage(path) {
  const html = fs.readFileSync(path, 'utf8');
  const script = html.split('<script>')[1].split('</script>')[0];
  assert.ok(script.length > 0, `${path} must have an inline script`);
  return {html, script};
}
const setup = readPage(SETUP);
const login = readPage(LOGIN);

/** Elemento DOM falso: só o que as páginas usam. */
function makeElement() {
  const el = {
    value: '', textContent: '', innerHTML: '', hidden: true, disabled: false,
    checked: false, dataset: {}, listeners: {},
    addEventListener(name, fn) { this.listeners[name] = fn; },
  };
  return el;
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
    querySelector(sel) {
      // O volume selecionado no setup: um rádio marcado com o UUID do HD.
      if (sel === 'input[name="hd"]:checked') return {value: '1234-ABCD'};
      return null;
    },
    addEventListener(name, fn) { doc.listeners[name] = fn; },
    listeners: {},
  };
  return doc;
}
function makeResponse(status, body) {
  return {ok: status >= 200 && status < 300, status, json: async () => body};
}
/** Roda o script da página num contexto vm e dispara o DOMContentLoaded. */
function runPage(script, {language = 'en-US', fetchImpl = async () => makeResponse(200, {})} = {}) {
  const calls = [];
  const document = makeDocument();
  const ctx = vm.createContext({
    document,
    navigator: {language},
    fetch: async (path, options) => { calls.push({path, options}); return fetchImpl(path, options, calls); },
  });
  vm.runInContext(script, ctx);
  assert.equal(typeof document.listeners.DOMContentLoaded, 'function', 'page must init on DOMContentLoaded');
  document.listeners.DOMContentLoaded();
  return {ctx, calls, document, el: id => document.getElementById(id)};
}
const flush = async () => { await new Promise(r => setImmediate(r)); await new Promise(r => setImmediate(r)); };
const headerOf = call => call.options.headers['X-Homedroid-Request'];

test('setup and login are single files with no external resources and no token storage', () => {
  for (const {html} of [setup, login]) {
    assert.doesNotMatch(html, /https?:\/\//, 'no absolute URL: the page must not load anything off-device');
    assert.doesNotMatch(html, /<script[^>]+src=/, 'no external script');
    assert.doesNotMatch(html, /<link[^>]+href=/, 'no external stylesheet');
    assert.doesNotMatch(html, /<img[^>]+src=/, 'no external image');
    assert.doesNotMatch(html, /localStorage|sessionStorage/, 'no token in browser storage');
  }
});

test('both catalogues have the same keys in English and PT-BR, and PT-BR is translated', () => {
  for (const {script} of [setup, login]) {
    const ctx = vm.createContext({document: makeDocument(), navigator: {language: 'en-US'}, fetch: async () => makeResponse(200, {})});
    vm.runInContext(script, ctx);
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
  }
});

test('the locale follows navigator.language with PT-BR fallback', () => {
  for (const language of ['pt-BR', 'pt-PT', 'pt', 'es', 'de', '']) {
    const ctx = vm.createContext({document: makeDocument(), navigator: {language}, fetch: async () => makeResponse(200, {})});
    vm.runInContext(setup.script, ctx);
    assert.equal(vm.runInContext('nuvoraLocale()', ctx), 'pt-BR', language);
    assert.match(vm.runInContext('T.title', ctx), /Configuração/);
  }
  for (const language of ['en-US', 'en-GB', 'en']) {
    const ctx = vm.createContext({document: makeDocument(), navigator: {language}, fetch: async () => makeResponse(200, {})});
    vm.runInContext(login.script, ctx);
    assert.equal(vm.runInContext('nuvoraLocale()', ctx), 'en', language);
    assert.match(vm.runInContext('T.submit', ctx), /Sign in/);
  }
});

test('the pages default to PT-BR in the static markup', () => {
  for (const {html} of [setup, login]) {
    assert.match(html, /<html lang="pt-BR">/);
  }
});

test('setup loads the status, renders the diagnosis and the drives, and warns about FAT32', async () => {
  const status = {
    setupDone: false, serverName: 'Nuvora', version: '0.1',
    model: 'MXQ 5G', abi: 'arm64-v8a', ramMb: 2048,
    volumes: [{uuid: '1234-ABCD', label: 'SanDisk USB', freeBytes: 200 * 1024 ** 3,
      totalBytes: 240 * 1024 ** 3, writable: true, filesystem: 'vfat'}],
    issues: ['Drive SanDisk USB is FAT32: files are limited to 4 GB'],
  };
  const page = runPage(setup.script, {language: 'pt-BR',
    fetchImpl: async path => makeResponse(200, path === '/api/nuvora/status' ? status : {})});
  await flush();
  assert.equal(page.calls.length, 1);
  assert.equal(page.calls[0].path, '/api/nuvora/status');
  assert.equal(headerOf(page.calls[0]), '1');
  assert.equal(page.el('setupBody').hidden, false);
  assert.equal(page.el('donePanel').hidden, true);
  assert.match(page.el('diag').innerHTML, /MXQ 5G/);
  assert.match(page.el('diag').innerHTML, /arm64-v8a/);
  assert.match(page.el('diag').innerHTML, /2048 MB/);
  assert.match(page.el('volumes').innerHTML, /SanDisk USB/);
  assert.match(page.el('volumes').innerHTML, /200 GB livres de 240 GB/);
  assert.match(page.el('volumes').innerHTML, /FAT32: cada arquivo fica limitado a 4 GB/);
  assert.match(page.el('issues').innerHTML, /files are limited to 4 GB/);
  // O diagnóstico também vale aninhado em `status.diagnosis` (desenho §2g).
  const nested = runPage(setup.script, {fetchImpl: async () => makeResponse(200, {setupDone: false, diagnosis: status})});
  await flush();
  assert.match(nested.el('diag').innerHTML, /MXQ 5G/);
});

test('setup already done hides the form and points to login', async () => {
  const page = runPage(setup.script, {fetchImpl: async () => makeResponse(200, {setupDone: true})});
  await flush();
  assert.equal(page.el('donePanel').hidden, false);
  assert.equal(page.el('setupBody').hidden, true);
  assert.equal(page.calls.length, 1);
});

test('setup submits the admin form to /api/nuvora/setup with the chosen drive', async () => {
  const page = runPage(setup.script, {fetchImpl: async (path, options) => {
    if (path === '/api/nuvora/status') return makeResponse(200, {setupDone: false, model: 'MXQ 5G', abi: 'arm64-v8a', ramMb: 2048, volumes: [], issues: []});
    return makeResponse(200, {ok: true, userId: 'u-1'});
  }});
  await flush();
  page.el('name').value = 'Zé';
  page.el('email').value = 'ze@example.com';
  page.el('password').value = 'correct-horse-battery';
  page.el('confirmPassword').value = 'correct-horse-battery';
  await page.el('setupForm').listeners.submit({preventDefault() {}});
  assert.equal(page.calls.length, 2);
  const call = page.calls[1];
  assert.equal(call.path, '/api/nuvora/setup');
  assert.equal(call.options.method, 'POST');
  assert.equal(headerOf(call), '1');
  assert.equal(call.options.headers['Content-Type'], 'application/json');
  assert.deepEqual(JSON.parse(call.options.body), {
    name: 'Zé', email: 'ze@example.com',
    password: 'correct-horse-battery', confirmPassword: 'correct-horse-battery',
    hdRoot: '1234-ABCD',
  });
  assert.equal(page.el('successPanel').hidden, false);
  assert.equal(page.el('setupBody').hidden, true);
  assert.equal(page.el('submitBtn').disabled, false, 'button must be usable again');
});

test('setup validates locally and shows the API error with its stable code', async () => {
  // Senhas diferentes: nada é enviado, erro localizado em PT-BR.
  let failSetup = false;
  const page = runPage(setup.script, {language: 'pt-BR', fetchImpl: async path => {
    if (path === '/api/nuvora/setup' && failSetup) return makeResponse(409, {error: 'A configuração já foi feita', code: 'SETUP_DONE'});
    return makeResponse(200, path === '/api/nuvora/status' ? {setupDone: false, volumes: [], issues: []} : {});
  }});
  await flush();
  page.el('name').value = 'Zé';
  page.el('email').value = 'ze@example.com';
  page.el('password').value = 'correct-horse-battery';
  page.el('confirmPassword').value = 'outra-senha';
  await page.el('setupForm').listeners.submit({preventDefault() {}});
  assert.equal(page.calls.length, 1, 'invalid form must not call the API');
  assert.equal(page.el('formError').hidden, false);
  assert.match(page.el('formError').textContent, /não conferem/);

  // Erro da API: mensagem em inglês + code estável (desenho §2h).
  page.el('confirmPassword').value = 'correct-horse-battery';
  page.calls.length = 0;
  failSetup = true;
  await page.el('setupForm').listeners.submit({preventDefault() {}});
  assert.equal(page.el('formError').hidden, false);
  assert.match(page.el('formError').textContent, /A configuração já foi feita/);
  assert.match(page.el('formError').textContent, /SETUP_DONE/);
  assert.equal(page.el('successPanel').hidden, true);
});

test('login posts credentials to /api/nuvora/login and shows a generic error on failure', async () => {
  const page = runPage(login.script, {language: 'pt-BR', fetchImpl: async (path, options) => {
    if (path === '/api/nuvora/status') return makeResponse(200, {setupDone: true});
    return makeResponse(401, {error: 'E-mail ou senha inválidos', code: 'INVALID_CREDENTIALS'});
  }});
  await flush();
  assert.equal(page.el('setupNotice').hidden, true);
  page.el('email').value = 'ze@example.com';
  page.el('password').value = 'senha-errada';
  await page.el('loginForm').listeners.submit({preventDefault() {}});
  assert.equal(page.calls.length, 2);
  const call = page.calls[1];
  assert.equal(call.path, '/api/nuvora/login');
  assert.equal(call.options.method, 'POST');
  assert.equal(headerOf(call), '1');
  assert.deepEqual(JSON.parse(call.options.body), {email: 'ze@example.com', password: 'senha-errada'});
  // Erro genérico: nunca revela se o e-mail existe nem o code da API.
  assert.equal(page.el('formError').hidden, false);
  assert.match(page.el('formError').textContent, /E-mail ou senha inválidos/);
  assert.doesNotMatch(page.el('formError').textContent, /INVALID_CREDENTIALS/);
  assert.equal(page.el('successPanel').hidden, true);
  assert.equal(page.el('submitBtn').disabled, false);
});

test('login succeeds without storing a token and warns when setup is missing', async () => {
  const page = runPage(login.script, {fetchImpl: async path => {
    if (path === '/api/nuvora/status') return makeResponse(200, {setupDone: false});
    return makeResponse(200, {ok: true, user: {id: 'u-1', name: 'Zé', email: 'ze@example.com', role: 'admin'}});
  }});
  await flush();
  assert.equal(page.el('setupNotice').hidden, false, 'missing setup must link to the setup page');
  page.el('email').value = 'ze@example.com';
  page.el('password').value = 'correct-horse-battery';
  await page.el('loginForm').listeners.submit({preventDefault() {}});
  assert.equal(page.el('successPanel').hidden, false);
  assert.equal(page.el('loginForm').hidden, true);
});

test('the pages only call the endpoints in the design', () => {
  const endpoints = new Set();
  for (const {script} of [setup, login]) {
    for (const m of script.matchAll(/['"]\/api\/nuvora\/[a-z-]+['"]/g)) endpoints.add(m[0].slice(1, -1));
  }
  assert.deepEqual([...endpoints].sort(), ['/api/nuvora/login', '/api/nuvora/setup', '/api/nuvora/status']);
});
