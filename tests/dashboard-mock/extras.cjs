// Mock endpoints for the console pages: databases and documents, domains, request logs, dynamic DNS, firewall,
// MCP and its agent, deployment settings/hooks/uploads/pipelines, MacroPads and paired computers.
// Everything is in memory and simulated: no SQLite file is opened, no DNS provider or computer is contacted.
'use strict';
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const net = require('node:net');
const crypto = require('node:crypto');
const F = require('./fixtures.cjs');

const hex = n => crypto.randomBytes(Math.ceil(n / 2)).toString('hex').slice(0, n);
const fail = (code, message) => { throw Object.assign(new Error(message), {code}); };
const ok = {ok: true};

// The dashboard's own MacroPads validator, so the mock rejects exactly what the page would flag.
function dashboardHelpers() {
  const html = fs.readFileSync(path.join(F.ASSETS, 'dashboard.html'), 'utf8');
  const a = html.indexOf('// ---- Console helpers'), b = html.indexOf('// ---- End console helpers');
  if (a < 0 || b < 0) return {macroProblems: () => []};
  const ctx = vm.createContext({bytes: n => n + ' B', URL, location: {}});
  vm.runInContext(html.slice(a, b) + '\nthis.macroProblems = macroProblems; this.themes = MP_THEMES;', ctx);
  return ctx;
}

// ---- Databases -------------------------------------------------------------------------------
const T = (name, cols, total, fks = []) => ({name, cols, total, fks});
const col = (name, type, pk = 0, notnull = 0) => ({name, type, pk, notnull});
const DB_SPECS = {
  blog: [
    T('users', [col('id', 'INTEGER', 1, 1), col('name', 'TEXT', 0, 1), col('email', 'TEXT'), col('created_at', 'TEXT')], 42),
    T('posts', [col('id', 'INTEGER', 1, 1), col('author_id', 'INTEGER', 0, 1), col('title', 'TEXT', 0, 1), col('body', 'TEXT'), col('published', 'INTEGER'), col('views', 'INTEGER')], 318, [['author_id', 'users']]),
    T('comments', [col('id', 'INTEGER', 1, 1), col('post_id', 'INTEGER', 0, 1), col('user_id', 'INTEGER'), col('body', 'TEXT')], 1204, [['post_id', 'posts'], ['user_id', 'users']]),
    T('tags', [col('id', 'INTEGER', 1, 1), col('name', 'TEXT', 0, 1)], 17),
    T('post_tags', [col('post_id', 'INTEGER', 1, 1), col('tag_id', 'INTEGER', 2, 1)], 640, [['post_id', 'posts'], ['tag_id', 'tags']]),
    T('images', [col('id', 'INTEGER', 1, 1), col('post_id', 'INTEGER'), col('data', 'BLOB'), col('alt', 'TEXT')], 96, [['post_id', 'posts']]),
  ],
  ha: [
    T('state_attributes', [col('attributes_id', 'INTEGER', 1, 1), col('hash', 'INTEGER'), col('shared_attrs', 'TEXT')], 5210),
    T('states', [col('state_id', 'INTEGER', 1, 1), col('entity_id', 'TEXT'), col('state', 'VARCHAR(255)'), col('attributes_id', 'INTEGER'), col('last_changed', 'TEXT')], 184210, [['attributes_id', 'state_attributes']]),
    T('events', [col('event_id', 'INTEGER', 1, 1), col('event_type', 'TEXT'), col('time_fired', 'REAL')], 20113),
  ],
  jf: [
    T('BaseItems', [col('Id', 'BLOB', 1, 1), col('Type', 'TEXT', 0, 1), col('Name', 'TEXT'), col('Path', 'TEXT'), col('RunTimeTicks', 'INTEGER')], 3480),
    T('UserData', [col('Key', 'TEXT', 1, 1), col('UserId', 'INTEGER'), col('ItemId', 'BLOB'), col('Played', 'INTEGER')], 912, [['ItemId', 'BaseItems']]),
  ],
  docs: [T('docs_notes', [col('id', 'TEXT', 1, 1), col('data', 'TEXT', 0, 1), col('created', 'INTEGER', 0, 1), col('updated', 'INTEGER', 0, 1)], 5)],
};
const NAMES = ['Ada Lovelace', 'Grace Hopper', 'Linus T.', 'Margaret H.', 'Alan Turing', 'Radia Perlman', 'Ken Thompson', 'Barbara Liskov'];
const WORDS = 'server home phone deploy cache build route proxy domain secure local cloud logs tunnel stream'.split(' ');
function cellFor(t, c, i) {
  const n = i + 1, nullable = !c.notnull && !c.pk;
  if (nullable && n % 9 === 0) return null;
  if (c.pk) return c.type === 'BLOB' ? {blob: 16, hex: crypto.createHash('md5').update(String(n)).digest('hex')} : c.type === 'TEXT' ? 'id-' + n : n;
  if (c.type === 'BLOB') return {blob: 18200 + n * 31, hex: '89504e470d0a1a0a0000000d49484452' + hex(16)};
  if (/name/i.test(c.name)) return NAMES[i % NAMES.length];
  if (/email/.test(c.name)) return NAMES[i % NAMES.length].toLowerCase().replace(/[^a-z]/g, '.') + '@example.com';
  if (/title/i.test(c.name)) return `${WORDS[i % WORDS.length]} ${WORDS[(i * 3 + 1) % WORDS.length]} notes #${n}`;
  if (/body|attrs|attributes|data|Path/.test(c.name) && c.type === 'TEXT') {
    if (n % 7 === 0) return {text: '{"friendly_name": "Living room", "unit": "°C", "history": [' + Array.from({length: 120}, (_, k) => k * 3).join(', ') + ']}'.slice(0, 2000), size: 6400 + n};
    return t.name.startsWith('docs') ? JSON.stringify({title: 'Hello ' + n}) : `Lorem ipsum ${WORDS[i % WORDS.length]} ${WORDS[(i + 5) % WORDS.length]} dolor sit amet.`;
  }
  if (/_at$|changed|created|updated/.test(c.name)) return new Date(1.75e12 + i * 86400000).toISOString().slice(0, 19).replace('T', ' ');
  if (/entity/.test(c.name)) return ['sensor.living_room_temp', 'light.kitchen', 'switch.fan', 'binary_sensor.door'][i % 4];
  if (/^state$/.test(c.name)) return ['on', 'off', '21.4', 'unavailable'][i % 4];
  if (c.type === 'REAL') return 1.75e9 + i * 0.5;
  if (/INT/.test(c.type)) return (n * 37) % 1000;
  return `${c.name}-${n}`;
}
function dbFiles() {
  const now = Date.now();
  return [
    {root: 'alpine', rootLabel: 'Alpine (configurações e bancos de dados dos apps)', path: 'home/homeassistant/.config/home-assistant_v2.db', name: 'home-assistant_v2.db', size: 184 * 1048576, walSize: 4 * 1048576, modified: now - 40000, wal: true, app: 'Home Assistant', inUse: true, key: 'ha'},
    {root: 'alpine', rootLabel: 'Alpine (configurações e bancos de dados dos apps)', path: 'var/lib/jellyfin/data/library.db', name: 'library.db', size: 96 * 1048576, walSize: 0, modified: now - 3600000, wal: false, app: 'Jellyfin', inUse: true, key: 'jf'},
    {root: 'alpine', rootLabel: 'Alpine (configurações e bancos de dados dos apps)', path: 'srv/my-blog/data/app.sqlite', name: 'app.sqlite', size: 2.4 * 1048576, walSize: 32768, modified: now - 86400000, wal: true, app: 'my-blog', inUse: false, key: 'blog'},
    {root: 'homedroid', rootLabel: 'Homedroid documents', path: 'docs.sqlite', name: 'docs.sqlite', size: 28672, walSize: 0, modified: now - 7200000, wal: false, app: null, inUse: false, key: 'docs'},
  ];
}
const sqlOf = t => `CREATE TABLE ${t.name} (${t.cols.map(c => `${c.name} ${c.type}${c.pk ? ' PRIMARY KEY' : ''}${c.notnull ? ' NOT NULL' : ''}`).join(', ')}${t.fks.map(([f, to]) => `, FOREIGN KEY (${f}) REFERENCES ${to}`).join('')})`;
function dbSchema(file) {
  const spec = DB_SPECS[file.key];
  const tables = spec.map(t => ({name: t.name, type: 'table', sql: sqlOf(t), internal: false,
    columns: t.cols.map(c => ({name: c.name, type: c.type, notnull: !!c.notnull, default: null, pk: c.pk})),
    indexes: [...(t.cols.some(c => c.pk && c.type !== 'INTEGER') ? [{name: `sqlite_autoindex_${t.name}_1`, unique: true, origin: 'pk', partial: false, columns: t.cols.filter(c => c.pk).map(c => c.name)}] : []),
      ...t.fks.map(([f]) => ({name: `idx_${t.name}_${f}`, unique: false, origin: 'c', partial: false, columns: [f]}))],
    foreignKeys: t.fks.map(([f, to]) => ({table: to, from: [f], to: null, onUpdate: 'NO ACTION', onDelete: f === 'post_id' ? 'CASCADE' : 'NO ACTION'})),
    rows: t.total, rowsCapped: t.total > 100000}));
  tables.push({name: 'sqlite_sequence', type: 'table', sql: 'CREATE TABLE sqlite_sequence(name,seq)', internal: true, columns: [{name: 'name', type: '', notnull: false, default: null, pk: 0}, {name: 'seq', type: '', notnull: false, default: null, pk: 0}], indexes: [], foreignKeys: [], rows: spec.length, rowsCapped: false});
  const relations = spec.flatMap(t => t.fks.map(([f, to]) => ({from: t.name, fromColumns: [f], to, toColumns: ['id']})));
  const f = {...file}; delete f.key;
  return {file: f, sqlite: '3.45.1', journal: file.wal ? 'wal' : 'delete', userVersion: 7, tables, relations, triggers: []};
}

function dbRoute(x, s, method, b, url, res, send) {
  const q = Object.fromEntries(url.searchParams);
  const files = dbFiles();
  const target = () => files.find(f => f.root === q.root && f.path === q.path) || fail(404, 'No such database');
  if (method === 'GET' && !s.length) return send(res, files.map(({key, ...f}) => f));
  if (method === 'GET' && s[0] === 'schema') return send(res, dbSchema(target()));
  if (method === 'GET' && s[0] === 'rows') {
    const file = target(), t = DB_SPECS[file.key].find(x => x.name === q.table) || fail(400, `No table ${q.table}`);
    const limit = Math.min(1000, Math.max(1, +q.limit || 100)), offset = Math.max(0, +q.offset || 0);
    const idx = Array.from({length: Math.max(0, Math.min(limit, t.total - offset))}, (_, k) => offset + k);
    if (q.order && t.cols.some(c => c.name === q.order) && q.dir === 'desc') idx.reverse();
    return send(res, {table: t.name, columns: t.cols.map(c => c.name), types: t.cols.map(c => c.type), offset, limit, total: t.total, totalCapped: false, rows: idx.map(i => t.cols.map(c => cellFor(t, c, i)))});
  }
  if (method === 'POST' && s[0] === 'query') {
    const file = files.find(f => f.root === b.root && f.path === b.path) || fail(404, 'No such database');
    const sql = String(b.sql || '').trim().replace(/;$/, ''), read = /^\s*(select|with|pragma|explain)\b/i.test(sql);
    if (!sql) fail(400, 'Enter a statement');
    if (/;\s*\S/.test(sql)) fail(400, 'Execute um comando por vez');
    if (!b.write && !read) fail(400, 'Só SELECT, WITH, PRAGMA e EXPLAIN rodam em modo de leitura; ative a escrita para alterar o banco de dados');
    if (b.write && !b.confirm) fail(400, 'Escrever altera o banco de dados: confirme primeiro');
    if (b.write && file.inUse) fail(409, `${file.app} está em execução e usa este banco de dados; pare-o antes de escrever nele`);
    if (/sleep|recursive.*select.*select/i.test(sql)) fail(408, 'Parou depois de 10 segundos; restrinja a consulta');
    const started = Date.now(), done = r => send(res, {rowsAffected: null, truncated: false, ...r, ms: 1.5 + (Date.now() - started) + (sql.length % 7)});
    if (!read) return done({columns: [], rows: [], rowsAffected: 3, ms: 4});
    const spec = DB_SPECS[file.key], tm = /from\s+"?(\w+)"?/i.exec(sql), t = tm && spec.find(x => x.name === tm[1]);
    if (tm && !t && !/sqlite_master/.test(sql)) fail(400, `no such table: ${tm[1]}`);
    if (/pragma\s+integrity_check/i.test(sql)) return done({columns: ['integrity_check'], rows: [['ok']]});
    if (/pragma\s+table_info/i.test(sql) && t) return done({columns: ['cid', 'name', 'type', 'notnull', 'dflt_value', 'pk'], rows: t.cols.map((c, i) => [i, c.name, c.type, c.notnull, null, c.pk])});
    if (/sqlite_master/i.test(sql)) return done({columns: ['name', 'type'], rows: [...spec.map(x => [x.name, 'table']), ['sqlite_sequence', 'table']].sort()});
    if (/count\s*\(\s*\*\s*\)/i.test(sql) && t) return done({columns: ['rows'], rows: [[t.total]]});
    if (/sqlite_version/i.test(sql)) return done({columns: ['sqlite_version()'], rows: [['3.45.1']]});
    if (t) {
      const lim = /limit\s+(\d+)/i.exec(sql), want = lim ? +lim[1] : 1e9, n = Math.min(want, t.total, 1000);
      const params = Array.isArray(b.params) ? b.params : [];
      return done({columns: t.cols.map(c => c.name), rows: Array.from({length: n}, (_, i) => t.cols.map(c => cellFor(t, c, i + (params.length ? +params[0] || 0 : 0)))), truncated: want > 1000 && t.total > 1000});
    }
    return done({columns: ['result'], rows: [[1]]});
  }
  return false;
}

// ---- Documents -------------------------------------------------------------------------------
function docState() {
  const t = Date.now();
  const mk = (col, o, i) => ({_id: o._id || hex(12), ...o, _created: t - (20 - i) * 3600000, _updated: t - (10 - i) * 600000});
  return {
    notes: [{title: 'Replace the router', status: 'open', tags: ['home'], priority: 2}, {title: 'Back up photos', status: 'done', tags: ['backup'], priority: 1}, {title: 'Renew domain', status: 'open', tags: ['dns'], priority: 3},
      {_id: 'groceries', title: 'Groceries', status: 'open', items: ['milk', 'bread', 'coffee']}, {title: 'Call mum', status: 'done', priority: 1}].map((o, i) => mk('notes', o, i)),
    bookmarks: Array.from({length: 12}, (_, i) => mk('bookmarks', {title: 'Bookmark ' + (i + 1), url: `https://example.com/${i + 1}`, visits: i * 3}, i)),
    settings: [mk('settings', {_id: 'theme', mode: 'dark', accent: '#6366f1'}, 0), mk('settings', {_id: 'locale', language: 'en', timezone: 'Europe/London'}, 1)],
  };
}
function docsRoute(x, s, method, b, url, res, send) {
  const docs = x.docs, col = s[0], id = s[1];
  const idOk = v => /^[A-Za-z0-9_.:-]{1,128}$/.test(v), nameOk = v => /^[A-Za-z0-9_-]{1,64}$/.test(v);
  const clean = o => { const c = {...o}; for (const k of ['_id', '_created', '_updated']) delete c[k]; return c; };
  if (!col) return method === 'GET' ? send(res, Object.entries(docs).map(([name, list]) => ({name, count: list.length}))) : false;
  if (!nameOk(col)) fail(400, 'Nomes de coleção usam letras, dígitos, - e _ (até 64)');
  if (method === 'POST' && !id) {
    const doc = docs[col] ||= [], _id = b._id || hex(24);
    if (!idOk(_id)) fail(400, 'Os IDs usam letras, dígitos e . _ : - (até 128)');
    if (doc.some(d => d._id === _id)) fail(409, `Já existe um documento ${_id} em ${col}`);
    const d = {...clean(b), _id, _created: Date.now(), _updated: Date.now()}; doc.push(d); return send(res, d, 201);
  }
  if (!docs[col]) fail(404, `No collection ${col}`);
  if (method === 'GET' && !id) {
    let filter = {}; try { filter = url.searchParams.get('q') ? JSON.parse(url.searchParams.get('q')) : {}; } catch { fail(400, 'Unexpected token in JSON'); }
    for (const v of Object.values(filter)) if (v && typeof v === 'object') fail(400, 'Os valores de filtro devem ser textos, números, booleanos ou nulos');
    const all = docs[col].filter(d => Object.entries(filter).every(([k, v]) => d[k] === v)), limit = Math.min(1000, +url.searchParams.get('limit') || 50), offset = +url.searchParams.get('offset') || 0;
    return send(res, {collection: col, total: all.length, offset, limit, items: all.slice(offset, offset + limit)});
  }
  if (method === 'DELETE' && !id) { delete docs[col]; return send(res, ok); }
  const d = docs[col].find(x => x._id === id);
  if (method === 'GET') return send(res, d || fail(404, `No document ${id}`));
  if (!d) fail(404, `No document ${id}`);
  if (method === 'PUT') { Object.keys(d).forEach(k => delete d[k]); Object.assign(d, clean(b), {_id: id, _created: d._created || Date.now(), _updated: Date.now()}); return send(res, d); }
  if (method === 'DELETE') { docs[col] = docs[col].filter(x => x !== d); return send(res, ok); }
  return false;
}

// ---- Domains, logs, DDNS, firewall -----------------------------------------------------------
const hostOk = h => { const s = String(h || '').trim().toLowerCase(); return s.includes('.') && s.split('.').every(l => /^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/.test(l)) && !/^\d+$/.test(s.split('.').at(-1)) ? s : null; };
function targetOk(t) {
  if (!t) return 'Escolha para onde o domínio aponta';
  if (t.type === 'deploy' || t.type === 'app') return /^[a-z0-9][a-z0-9-]{0,63}$/.test(t.id || '') ? null : `Choose a ${t.type === 'app' ? 'app' : 'deployment'}`;
  if (t.type === 'static') return !t.path || t.path.split('/').every(p => /^[A-Za-z0-9._~@+-]+$/.test(p) && p !== '.' && p !== '..') ? null : 'A pasta deve ficar dentro de ~/www, como "blog"';
  if (t.type === 'port') return Number.isInteger(t.port) && t.port >= 1 && t.port <= 65535 && ![8080, 8800, 8801].includes(t.port) ? null : "Digite a porta local em que o serviço escuta (não 8080, 8800 ou 8801, que são do próprio Nuvora)";
  return `Unknown target type "${String(t.type).slice(0, 20)}"`;
}
function domainsState() {
  const t = Date.now();
  return [
    {id: 'a1b2c3d4e5f6', host: 'blog.example.com', target: {type: 'deploy', id: 'my-blog'}, headers: {'X-Frame-Options': 'DENY', '-Server': ''}, routes: [{path: '/api', target: {type: 'deploy', id: 'api-server'}, strip: true}],
      token: hex(32), verified: true, verifiedAt: t - 5 * 86400000, verifyError: null},
    {id: 'f6e5d4c3b2a1', host: 'photos.example.org', target: {type: 'app', id: 'jellyfin'}, headers: {}, routes: [], token: hex(32), verified: false, verifiedAt: 0, verifyError: 'https://photos.example.org: Unable to resolve host "photos.example.org"'},
  ];
}
function logsState() {
  const t = Date.now(), hosts = ['blog.example.com', 'blog.example.com', 'blog.example.com', 'photos.example.org'];
  const paths = ['/', '/posts/hello-world', '/api/posts?limit=20', '/assets/app.css', '/favicon.ico', '/wp-login.php', '/api/comments', '/rss.xml', '/posts/mock-server'];
  const statuses = [200, 200, 200, 200, 200, 304, 301, 404, 404, 500, 403];
  return Array.from({length: 260}, (_, i) => {
    const status = statuses[(i * 7 + 3) % statuses.length], bad = i % 13 === 0;
    return {time: t - (260 - i) * 41000, host: hosts[i % hosts.length], method: i % 11 === 0 ? 'POST' : 'GET', uri: paths[(i * 5) % paths.length], status: bad ? 502 : status,
      duration: Math.round((2 + ((i * 37) % 140) + (bad ? 900 : 0)) * 1000) / 1000, size: status === 304 ? 0 : 400 + ((i * 7919) % 90000), remote: `${[203, 198, 51, 192][i % 4]}.${(i * 3) % 250}.${(i * 11) % 250}.${(i % 200) + 1}`};
  });
}
function ddnsState() {
  const t = Date.now();
  return [
    {id: 'c0ffee000001', provider: 'duckdns', domain: 'myhome', token: '***', ipv6: false, enabled: true, ip: '203.0.113.42', lastUpdate: t - 1800000, lastCheck: t - 120000, result: 'ok', error: null},
    {id: 'c0ffee000002', provider: 'cloudflare', zone: 'example.com', record: 'home.example.com', proxied: false, token: '***', ipv6: true, enabled: true, ip: '203.0.113.42', ipv6Address: '2001:db8::42', lastUpdate: t - 86400000, lastCheck: t - 120000, result: 'error', error: 'Authentication error (10000): the token can’t edit this zone'},
  ];
}
function ddnsUpsert(x, b) {
  const old = x.ddns.find(e => e.id === b.id), provider = b.provider || old?.provider;
  const token = !b.token || b.token === '***' ? (old?.provider === provider ? old.token : '') : String(b.token).trim();
  if (!token) fail(400, 'Digite o token');
  if (/\s/.test(token)) fail(400, "Esse token não parece correto");
  const e = {id: old?.id || hex(12), provider, token: '***', ipv6: !!b.ipv6, enabled: b.enabled !== false, ip: old?.ip, ipv6Address: old?.ipv6Address, lastUpdate: old?.lastUpdate, lastCheck: old?.lastCheck, result: old?.result, error: old?.error};
  if (provider === 'duckdns') {
    const names = String(b.domain || '').split(',').map(v => v.trim().toLowerCase().replace(/\.duckdns\.org$/, '')).filter(Boolean);
    if (!names.length || names.length > 5 || !names.every(n => /^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/.test(n))) fail(400, 'Digite seu nome no DuckDNS, como myhome (para myhome.duckdns.org)');
    e.domain = names.join(',');
  } else if (provider === 'cloudflare') {
    const zone = String(b.zone || '').trim().toLowerCase();
    if (!/^[0-9a-f]{32}$/.test(zone) && !hostOk(zone)) fail(400, "Digite o ID da zona ou o domínio da zona, como example.com");
    const record = hostOk(b.record); if (!record) fail(400, "Digite o nome completo do registro, como home.example.com");
    Object.assign(e, {zone, record, proxied: !!b.proxied});
  } else fail(400, 'Escolha DuckDNS ou Cloudflare');
  if (!old && x.ddns.length >= 32) fail(409, "Esse é o máximo de entradas que esta lista comporta");
  const i = x.ddns.findIndex(v => v.id === e.id);
  if (i >= 0) x.ddns[i] = {...e, token}; else x.ddns.push({...e, token});
  const stored = x.ddns.find(v => v.id === e.id); Object.assign(stored, {ip: '203.0.113.42', lastUpdate: Date.now(), lastCheck: Date.now(), result: 'ok', error: null});
  return pub(stored);
}
const pub = e => ({...e, token: '***'});
const cidrList = (rules, scope, action) => rules.filter(r => (r.scope === 'all' || r.scope === scope) && r.action === action);
function blockOf(cidrs) { const bl = new net.BlockList(); for (const c of cidrs) { const [a, p] = c.split('/'); const fam = net.isIPv6(a) ? 'ipv6' : 'ipv4'; if (p === undefined) bl.addAddress(a, fam); else bl.addSubnet(a, +p, fam); } return bl; }
function fwAllowsServer(rules, scope, ip) {
  const fam = net.isIPv6(ip) ? 'ipv6' : 'ipv4';
  if (ip === '127.0.0.1' || ip === '::1') return true;
  if (blockOf(cidrList(rules, scope, 'deny').map(r => r.cidr)).check(ip, fam)) return false;
  const allow = cidrList(rules, scope, 'allow');
  return !allow.length || blockOf(allow.map(r => r.cidr)).check(ip, fam);
}
function firewallRoute(x, s, method, b, res, send) {
  const you = '192.168.1.23';
  if (method === 'GET') return send(res, {rules: x.firewall, you, panel: false});
  if (method !== 'POST') return false;
  const rules = b.rules || [];
  if (rules.length > 200) fail(400, "Isso é mais do que 200 regras");
  const out = rules.map((r, i) => {
    if (!['allow', 'deny'].includes(r.action)) fail(400, `Regra ${i + 1}: action deve ser allow ou deny`);
    const c = String(r.cidr || '').trim(), [a, p] = c.split('/');
    if (!net.isIP(a) || (p !== undefined && !(/^\d{1,3}$/.test(p) && +p <= (net.isIPv6(a) ? 128 : 32)))) fail(400, `Rule ${i + 1}: "${c.slice(0, 60)}" isn't an IP address or range like 192.168.1.0/24`);
    const scope = r.scope || 'all'; if (!['dashboard', 'web', 'all'].includes(scope)) fail(400, `Regra ${i + 1}: scope deve ser dashboard, web ou all`);
    return {action: r.action, cidr: c, scope, note: String(r.note || '').trim().slice(0, 80)};
  });
  if (!fwAllowsServer(out, 'dashboard', you)) fail(409, `Estas regras bloqueariam seu próprio endereço (${you}) do painel`);
  if (out.some(r => r.cidr === '10.66.66.0/24' && r.action === 'deny' && r.scope !== 'dashboard')) fail(409, 'O Caddy rejeitou as regras web: erro simulado do Caddy');
  x.firewall = out; return send(res, {rules: out, you, panel: false});
}

function domainsRoute(x, s, method, b, url, res, send, F2) {
  if (method === 'GET' && !s.length) return send(res, {domains: x.domains, error: x.domainsError, config: '/data/data/dev.homedroid/files/etc/Caddyfile.d/homedroid-domains.caddy'});
  if (method === 'GET' && s[0] === 'logs') {
    x.logs.push(...Array.from({length: 2}, (_, i) => ({...x.logs[(Date.now() + i) % x.logs.length], time: Date.now() - i * 900})));
    const host = url.searchParams.get('host'), status = (url.searchParams.get('status') || '').replace(/xx$/, ''), limit = Math.min(1000, +url.searchParams.get('limit') || 100);
    const list = x.logs.filter(e => (!host || e.host === host) && (!status || String(e.status).startsWith(status))).slice(-limit).reverse();
    return send(res, {entries: list});
  }
  if (method === 'POST' && !s.length) {
    const old = x.domains.find(d => d.id === b.id), host = hostOk(b.host);
    if (!host) fail(400, 'Digite um nome de domínio, como blog.example.com');
    const te = targetOk(b.target); if (te) fail(400, te);
    for (const [k, v] of Object.entries(b.headers || {})) { if (!/^-?[A-Za-z0-9!#$%&'*+.^_`|~-]{1,100}$/.test(k)) fail(400, `"${k.slice(0, 40)}" isn't a valid header name`); if (/["\\\n]/.test(String(v))) fail(400, `The value of ${k} can't contain quotes, backslashes or line breaks`); }
    const seen = new Set();
    (b.routes || []).forEach((r, i) => { if (!/^\/[A-Za-z0-9._~@+\/-]*$/.test(r.path) || r.path === '/') fail(400, `Rota ${i + 1}: o caminho deve ser como /api`); if (seen.has(r.path)) fail(400, `O caminho ${r.path} está listado duas vezes`); seen.add(r.path); const e = targetOk(r.target); if (e) fail(400, `Route ${r.path}: ${e}`); });
    if (x.domains.some(d => d.host === host && d.id !== old?.id)) fail(409, `${host} já está configurado`);
    if (host.startsWith('rejected.')) fail(409, 'O Caddy rejeitou a configuração: adapting config using caddyfile: parsing caddyfile tokens for \'reverse_proxy\': erro simulado em Caddyfile.d/homedroid-domains.caddy:12');
    const same = old && old.host === host;
    const d = {id: old?.id || hex(12), host, target: b.target, headers: b.headers || {}, routes: (b.routes || []).map(r => ({path: r.path, target: r.target, strip: !!r.strip})), token: old?.token || hex(32),
      verified: !!(same && old.verified), verifiedAt: same ? old.verifiedAt : 0, verifyError: same ? old.verifyError : null};
    const i = x.domains.indexOf(old); if (i >= 0) x.domains[i] = d; else x.domains.push(d);
    return send(res, d);
  }
  if (method === 'DELETE' && s.length === 1) { need(x.domains.find(d => d.id === s[0]), 'Domínio não encontrado'); x.domains = x.domains.filter(d => d.id !== s[0]); return send(res, ok); }
  if (method === 'POST' && s[1] === 'verify') {
    const d = need(x.domains.find(v => v.id === s[0]), 'Domínio não encontrado');
    x.verifyTries[d.id] = (x.verifyTries[d.id] || 0) + 1;
    if (d.host.includes('blog') || x.verifyTries[d.id] > 1) Object.assign(d, {verified: true, verifiedAt: Date.now(), verifyError: null});
    else Object.assign(d, {verified: false, verifyError: `http://${d.host}: a conexão esgotou o tempo. Confira o nome público do túnel ou seu redirecionamento de portas.`});
    return send(res, d);
  }
  return false;
}
const need = (v, m = 'Não encontrado') => v || fail(404, m);

// ---- MCP -------------------------------------------------------------------------------------
const MCP_TOOLS = [['get_status', 'Estado do celular', 0], ['list_services', 'Listar serviços', 0], ['get_service_logs', 'Registros do serviço', 0], ['restart_service', 'Reiniciar o serviço', 1], ['list_modules', 'Listar módulos', 0],
  ['list_deployments', 'Listar publicações', 0], ['redeploy', 'Redeploy', 1], ['list_files', 'Listar arquivos', 0], ['read_text_file', 'Ler arquivo de texto', 0], ['wake_on_lan', 'Wake on LAN', 1], ['network_info', 'Informações de rede', 0]];
function mcpState() {
  const t = Date.now();
  return {enabled: true, allowWrite: false, token: 'hdm_' + hex(40), pending: [], audit: [
    {time: t - 3600000, client: '192.168.1.40', via: 'mcp', tool: 'get_status', args: '{}', ok: true}, {time: t - 3000000, client: '192.168.1.40', via: 'mcp', tool: 'list_services', args: '{}', ok: true},
    {time: t - 1800000, client: '192.168.1.40', via: 'mcp', tool: 'get_service_logs', args: '{"name":"caddy","lines":50}', ok: true}, {time: t - 900000, client: '127.0.0.1', via: 'agent', tool: 'list_deployments', args: '{}', ok: true},
    {time: t - 300000, client: '192.168.1.40', via: 'mcp', tool: 'read_text_file', args: '{"root":"home","path":"../etc/passwd"}', ok: false, error: 'Outside this location'}]};
}
function mcpRoute(x, p, s, method, b, res, send) {
  const m = x.mcp, a = s.join('/');
  const settings = () => ({enabled: m.enabled, allowWrite: m.allowWrite, versions: ['2025-06-18', '2025-03-26', '2024-11-05'], urls: ['http://192.168.1.20:8800/mcp', 'http://100.101.102.103:8800/mcp'],
    sseUrls: ['http://192.168.1.20:8800/mcp/sse', 'http://100.101.102.103:8800/mcp/sse'], tailscaleUrl: 'https://homedroid.<your-tailnet>.ts.net/mcp', tools: MCP_TOOLS.map(([name, title, write]) => ({name, title, write: !!write}))});
  if (a === 'settings') {
    if (method === 'POST') { for (const k of ['enabled', 'allowWrite']) if (k in b) { if (typeof b[k] !== 'boolean') fail(400, `${k} deve ser true ou false`); m[k] = b[k]; } }
    return send(res, settings());
  }
  if (a === 'token') { if (method === 'POST') m.token = 'hdm_' + hex(40); return send(res, {token: m.token}); }
  if (a === 'audit') return send(res, {entries: m.audit.slice(-(+x.auditLimit || 100))});
  if (a === 'agent/pending') return send(res, {pending: m.pending});
  if (a === 'agent' && method === 'POST') {
    const text = String(b.message || '').trim();
    if (!text || text.length > 8000) fail(400, 'Escreva uma mensagem (até 8000 caracteres)');
    const models = F.aiModels(p); if (!models.length) fail(409, 'Configure um modelo em IA primeiro: um neste celular ou um serviço na nuvem');
    const model = models.find(v => v.id === b.model) || models[0], calls = [], now = Date.now();
    const run = (name, args, result) => { m.audit.push({time: now, client: '192.168.1.20', via: 'agent', tool: name, args: JSON.stringify(args), ok: true}); calls.push({name, args, result}); };
    let reply;
    const restart = /restart\s+([a-z0-9-]+)/i.exec(text);
    if (restart) {
      const id = hex(16), tool = MCP_TOOLS.find(t => t[0] === 'restart_service');
      calls.push({name: 'restart_service', args: {name: restart[1]}, pending: true, id}); m.pending.push({id, name: tool[0], title: tool[1], args: {name: restart[1]}, created: now});
      reply = `Enfileirei uma reinicialização de ${restart[1]}. Ela só roda depois que você aprovar.`;
    } else if (/storage|disk|battery|status|temperature|memory/i.test(text)) {
      const st = F.status(p), used = Math.round((1 - st.storageFreeMb / st.storageTotalMb) * 100);
      run('get_status', {}, JSON.stringify({battery: st.battery, charging: st.charging, ramFreeMb: st.ramFreeMb, storageFreeMb: st.storageFreeMb, storageTotalMb: st.storageTotalMb, uptime: st.uptime}));
      reply = `Seu celular está bem: **${used}% do armazenamento** está em uso (${(st.storageFreeMb / 1024).toFixed(0)} GB livres) e a bateria está em ${st.battery}%.`;
    } else if (/service|running/i.test(text)) {
      run('list_services', {}, F.serviceList(p).slice(0, 4).map(v => `${v.name}: ${v.state}`).join('\n'));
      reply = 'Tudo o que importa está rodando: caddy, sshd e seus apps. Abra **Módulos** para ver a lista completa.';
    } else reply = `Posso consultar o estado, os serviços, os registros e os arquivos do seu celular, ou enfileirar mudanças para sua aprovação. Você perguntou: “${text.slice(0, 80)}”. Tente “Quanto armazenamento resta?” ou “Reinicie o sshd”.`;
    return send(res, {reply, toolCalls: calls, model: model.id, where: model.local ? 'local' : 'cloud', pending: m.pending});
  }
  if (a === 'agent/approve' || a === 'agent/reject') {
    const i = m.pending.findIndex(v => v.id === b.id); if (i < 0) fail(404, 'Essa ação não existe mais; ask the agent again');
    const [q] = m.pending.splice(i, 1);
    if (a === 'agent/reject') { m.audit.push({time: Date.now(), client: '192.168.1.20', via: 'agent', tool: q.name, args: JSON.stringify(q.args), ok: false, error: 'rejeitado pelo usuário'}); return send(res, ok); }
    m.audit.push({time: Date.now(), client: '192.168.1.20', via: 'agent (approved)', tool: q.name, args: JSON.stringify(q.args), ok: true});
    return send(res, {ok: true, id: q.id, name: q.name, result: `Restarted ${q.args.name}`});
  }
  return false;
}

// ---- Deployment extras -----------------------------------------------------------------------
function runsState() {
  const t = Date.now(), mk = (i, status, steps) => ({id: `${String(t - i * 3600000).padStart(13, '0')}-${hex(4)}`, trigger: ['push', 'manual', 'hook'][i % 3], status, started: t - i * 3600000, ms: steps.reduce((a, s) => a + s.ms, 0), steps});
  const st = (name, status, ms, log = '') => ({name, status, ms, log});
  return [
    mk(1, 'passed', [st('Install', 'passed', 8200, 'added 214 packages in 8s\n'), st('Test', 'passed', 5600, '> my-blog@1.4.0 test\n> vitest run\n\n ✓ src/posts.test.ts (12 tests) 340ms\n ✓ src/api.test.ts (8 tests) 210ms\n\n Test Files  2 passed (2)\n      Tests  20 passed (20)\n'), st('Lint', 'passed', 2100, '')]),
    mk(5, 'failed', [st('Install', 'passed', 7900, 'added 214 packages in 8s\n'), st('Test', 'failed', 4300, '> vitest run\n\n ✓ src/posts.test.ts (12 tests)\n ✗ src/api.test.ts > GET /api/posts returns 20 items\n   AssertionError: expected 19 to equal 20\n\n Test Files  1 failed | 1 passed (2)\nnpm ERR! Test failed. See above for more details.\n'), st('Lint', 'skipped', 0, '')]),
    mk(30, 'passed', [st('Install', 'passed', 8100), st('Test', 'passed', 5400), st('Lint', 'passed', 2000)]),
  ];
}
function deployExtras(x, p, s, method, b, raw, url, res, send, later, stepMs) {
  const d = (p.deploys.find(v => v.id === s[1])) || fail(404, `no deployment ${s[1]}`), act = s[2], runs = (x.runs[d.id] ||= d.id === 'my-blog' ? runsState() : []);
  const json = () => F.deployJson(p, d);
  if (act === 'settings' && method === 'POST') {
    if (d.replica) fail(400, 'esta é uma cópia da publicação de outro celular: altere lá');
    if ('env' in b) { const env = b.env || {}; if (Object.keys(env).some(k => !/^[A-Za-z_][A-Za-z0-9_]*$/.test(k))) fail(400, 'os nomes das variáveis de ambiente devem ser letras, dígitos e _'); if (Object.values(env).some(v => v === '***')) fail(400, 'masked values can\'t be saved'); d.env = env; }
    for (const k of ['branch', 'build', 'start', 'runtime', 'autoDeploy', 'replicated']) if (k in b) d[k] = b[k];
    if (!['auto', 'node', 'python', 'go', 'php', 'bun', 'deno', 'static'].includes(d.runtime)) fail(400, `unknown runtime ${d.runtime}`);
    if ('balanced' in b) {
      if (b.balanced) {
        const bal = b.balanced; if (!(bal.port >= 1024 && bal.port <= 65535)) fail(400, 'a porta do balanceador deve ficar entre 1024 e 65535');
        if (p.deploys.some(o => o !== d && (o.port === bal.port || o.balanced?.port === bal.port)) || bal.port === d.port) fail(400, `a porta do balanceador ${bal.port} já está em uso`);
        if (!['round_robin', 'first', 'least_conn', 'ip_hash', 'random'].includes(bal.policy)) fail(400, `unknown balancing policy ${bal.policy}`);
        if (!/^\/[A-Za-z0-9._~\/?&=%+-]*$/.test(bal.healthUri || '/')) fail(400, 'o caminho da verificação de saúde deve começar com / e não ter espaços');
        if (!(bal.interval >= 2 && bal.interval <= 3600)) fail(400, 'o intervalo da verificação de saúde deve ser de 2 a 3600 segundos');
        d.balanced = {port: bal.port, policy: bal.policy, healthUri: bal.healthUri || '/', interval: bal.interval};
      } else d.balanced = null;
    }
    if ('pipeline' in b) { if (b.pipeline.length > 30) fail(400, 'a pipeline can have at most 30 steps'); b.pipeline.forEach((st, i) => { if (!String(st.run || '').trim()) fail(400, `pipeline step ${i + 1} needs a run command`); }); d.pipeline = b.pipeline.map((st, i) => ({name: st.name || `Step ${i + 1}`, run: st.run})); }
    return send(res, json());
  }
  if (act === 'token' && method === 'POST') {
    if (b.kind === 'webhook') { d.webhookSecret = 'whsec_' + hex(40); return send(res, {webhookSecret: d.webhookSecret, url: `/hooks/github/${d.id}`}); }
    d.token = 'hd_' + hex(40); return send(res, {token: d.token, url: `/hooks/deploy/${d.id}`});
  }
  if (act === 'upload' && method === 'POST') {
    if (d.source !== 'upload') fail(409, `${d.name} deploys from Git`);
    if (!raw.length) fail(400, 'Envie o .zip ou .tar.gz como corpo da solicitação');
    const commit = 'upload-' + crypto.createHash('sha256').update(raw).digest('hex').slice(0, 12);
    const apply = () => { d.commit = commit; d.error = null; };
    if (url.searchParams.get('wait') === '1') return new Promise(r => later(() => { apply(); r(send(res, {ok: true, commit})); }, 900));
    later(apply); return send(res, {ok: true, queued: true});
  }
  if (act === 'pipeline' && method === 'POST') {
    if (!d.pipeline?.length) fail(409, 'Sem pipeline: adicione .homedroid/pipeline.json ao projeto ou defina as etapas');
    const run = {id: `${String(Date.now()).padStart(13, '0')}-${hex(4)}`, trigger: 'manual', status: 'queued', started: Date.now(), ms: 0, steps: d.pipeline.map(st => ({name: st.name, status: 'pending', ms: 0, log: ''}))};
    runs.unshift(run);
    run.steps.forEach((st, i) => {
      later(() => { run.status = 'running'; st.status = 'running'; st.log = `$ ${d.pipeline[i].run}\n`; }, i * 3 * stepMs + 1);
      later(() => { st.status = 'passed'; st.ms = 1500 + i * 900; st.log += 'ok\n'; run.ms += st.ms; if (i === run.steps.length - 1) run.status = 'passed'; }, i * 3 * stepMs + 2 * stepMs);
    });
    return send(res, {ok: true, run: run.id});
  }
  if (act === 'runs' && method === 'GET') {
    if (s[3]) return send(res, need(runs.find(r => r.id === s[3]), 'Execução não encontrada'));
    return send(res, {runs: runs.map(r => ({...r, steps: r.steps.map(({log, ...st}) => st)}))});
  }
  return false;
}

// ---- MacroPads and paired computers ----------------------------------------------------------
function starterDeck() {
  const a = (label, icon, action, color = '#285A78') => ({label, icon, action, color, textColor: '#FFFFFF', disabled: false});
  const media = k => ({kind: 'media', key: k}), hot = (...keys) => ({kind: 'hotkey', keys});
  const list = [a('Reproduzir / pausar', 'play', media('play_pause')), a('Anterior', 'previous', media('previous')), a('Próxima', 'next', media('next')), {...a('Silenciar o microfone', 'mic-off', hot('ctrl', 'shift', 'm'), '#67509B'), toggle: {label: 'Ativar o microfone', icon: 'mic', color: '#A53E54'}},
    a('Captura de tela', 'screenshot', {kind: 'key', key: 'printscreen'}), a('Diminuir o volume', 'volume-down', media('volume_down')), a('Aumentar o volume', 'volume-up', media('volume_up')), a('Silenciar', 'volume-mute', media('mute')), a('Bloquear a tela', 'lock', hot('meta', 'l'), '#67509B'),
    a('Navegador', 'browser', {kind: 'open', target: 'https://example.com'}), a('Copiar', 'copy', hot('ctrl', 'c')), a('Colar', 'paste', hot('ctrl', 'v')), a('Desfazer', 'undo', hot('ctrl', 'z')), a('Refazer', 'redo', hot('ctrl', 'shift', 'z')),
    {...a('Home Assistant', 'light', {kind: 'http', method: 'POST', url: 'http://homeassistant.local:8123/api/webhook/REPLACE_ME', body: ''}, '#806331'), disabled: true}];
  const buttons = list.map((b, i) => ({id: 'b-' + (i + 1), row: Math.floor(i / 5), col: i % 5, ...b}));
  const second = [a('Ambiente dev', 'terminal', {kind: 'sequence', steps: [{kind: 'launch', path: 'code', args: ['.']}, {kind: 'hotkey', keys: ['ctrl', '`'], delayMs: 800}]}, '#1F6F6B'), a('Documentação', 'browser', {kind: 'open', target: 'https://developer.mozilla.org'}), a('Voltar', 'back', {kind: 'back'}, '#444B57')]
    .map((b, i) => ({id: 'b-' + (20 + i), row: 0, col: i, ...b}));
  const looks = F.macroLooks();
  return {version: 2, look: looks.deck, profiles: [{id: 'p-default', name: 'Dia a dia', rows: 3, cols: 5, pages: [{id: 'pg-1', name: 'Principal', buttons: [...buttons, {id: 'b-19', row: 2, col: 4, ...a('Mais', 'page', {kind: 'page', page: 'pg-2'}, '#444B57')}].slice(0, 15)}, {id: 'pg-2', name: 'Trabalho', buttons: second}]},
    {id: 'p-stream', name: 'Streaming', look: looks.streaming, rows: 2, cols: 4, pages: [{id: 'pg-s1', name: 'Cenas', buttons: [{id: 'b-40', row: 0, col: 0, ...a('Entrar ao vivo', 'camera', hot('ctrl', 'alt', 'l'), '#A53E54')}, {id: 'b-41', row: 0, col: 1, ...a('Silenciar', 'mic-off', hot('ctrl', 'alt', 'm'), '#67509B')}]}]}]};
}
function desktopState() {
  const t = Date.now();
  return {assets: F.macroAssets(), computers: [{id: 'c-3f2a9b10', name: 'Notebook do trabalho', os: 'windows', online: true, lastSeen: t - 4000}, {id: 'c-77aa01de', name: 'Desktop do estúdio', os: 'linux', online: false, lastSeen: t - 3 * 86400000}], deck: starterDeck(), code: null};
}
/** The mock's copy of the phone's byte sniffing: the mime type for a valid [kind] file, else null. */
function assetKind(kind, raw) {
  const at = (i, ...v) => raw.length > i + v.length && v.every((c, k) => raw[i + k] === c), text = (i, t) => raw.length > i + t.length && raw.subarray(i, i + t.length).toString('latin1') === t;
  if (kind === 'image') return at(0, 0xFF, 0xD8, 0xFF) ? 'image/jpeg' : at(0, 0x89, 0x50, 0x4E, 0x47) ? 'image/png' : text(0, 'RIFF') && text(8, 'WEBP') ? 'image/webp' : null;
  if (kind === 'font') return at(0, 0, 1, 0, 0) || text(0, 'true') ? 'font/ttf' : text(0, 'OTTO') ? 'font/otf' : null;
  return null;
}
function macroRoute(x, H, route, method, b, res, send, raw, url, ctx = {}) {
  const dk = x.desktop;
  if (route === 'macropads' && method === 'GET') return send(res, {...JSON.parse(JSON.stringify(dk.deck)), computers: dk.computers});
  if (route === 'macropads' && method === 'PUT') {
    if (JSON.stringify(b).length > 524288) fail(400, 'O deck passa de 512 KB');
    const {computers, ...model} = b, problems = H.macroProblems(model);
    if (problems.length) fail(400, problems[0]);
    // Like the phone, every referenced image or font must have been uploaded (and be of the right kind).
    const refs = [];
    const scan = (look, where) => { if (look?.bg?.image) refs.push([look.bg.image, 'image']); if (look?.font?.custom) refs.push([look.font.custom, 'font']); };
    scan(model.look); for (const p of model.profiles) { scan(p.look); for (const g of p.pages) { scan(g.look); for (const k of g.buttons) if (k.image) refs.push([k.image, 'image']); } }
    for (const [id, kind] of refs) if (dk.assets.get(id)?.kind !== kind) fail(400, `Unknown ${kind} asset ${id}`);
    dk.deck = model; return send(res, ok);
  }
  if (route === 'macropads/themes' && method === 'GET') return send(res, H.themes.map(t => ({id: t.id, name: t.name, look: JSON.parse(JSON.stringify(t.look))})));
  if (route === 'macropads/assets' && method === 'GET') return send(res, [...dk.assets.values()].map(({data, mime, ...a}) => ({...a, bytes: data.length})));
  if (route === 'macropads/assets' && method === 'POST') {
    const kind = url.searchParams.get('kind'), name = (url.searchParams.get('name') || '').slice(0, 40), ext = assetKind(kind, raw);
    if (raw.length < 1 || raw.length > 1048576) fail(400, 'Os arquivos devem ter de 1 byte a 1 MB');
    if (!ext) fail(400, kind === 'font' ? 'Use um arquivo de fonte .ttf ou .otf' : kind === 'image' ? 'Use uma imagem JPEG, PNG ou WebP' : 'kind deve ser image ou font');
    if (dk.assets.size >= 40) fail(400, 'Imagens e fontes demais; remova as não usadas primeiro');
    const id = 'a-' + hex(16), a = {id, kind, name, mime: ext, data: Buffer.from(raw)}; dk.assets.set(id, a);
    return send(res, {id, kind, bytes: raw.length, name});
  }
  const asset = /^macropads\/assets\/([^/]+)$/.exec(route);
  if (asset && ['GET', 'DELETE'].includes(method)) {
    const a = dk.assets.get(asset[1]) || fail(404, 'Imagem ou fonte não encontrada');
    if (method === 'GET') return send(res, a.data, 200, {'Content-Type': a.mime, 'Cache-Control': 'private, max-age=3600'});
    if (JSON.stringify(dk.deck).includes(`"${a.id}"`)) fail(409, 'Este arquivo é usado pelo deck; remova-o do visual primeiro');
    dk.assets.delete(a.id); return send(res, ok);
  }
  if (route === 'macropads/press' && method === 'POST') {
    const p = dk.deck.profiles.find(v => v.id === b.profile) || fail(409, 'Perfil desconhecido'), g = p.pages.find(v => v.id === b.page) || fail(409, 'Página desconhecida'), k = g.buttons.find(v => v.id === b.button) || fail(409, 'Botão desconhecido');
    if (k.disabled) fail(409, 'Configure este botão e ative-o no editor primeiro');
    if (['page', 'profile', 'back'].includes(k.action.kind)) return send(res, {ok: true, navigation: k.action});
    if (k.action.kind === 'http') { if (/REPLACE_ME/.test(k.action.url)) fail(409, 'HTTP 404'); return send(res, {ok: true}); }
    const target = k.computer || k.action.computer, list = target ? dk.computers.filter(c => c.id === target) : dk.computers.filter(c => c.online);
    if (!list.length || list.some(c => !c.online)) fail(409, 'O computador está offline; abra o Nuvora Desktop');
    if (k.action.kind === 'command') fail(409, 'Os comandos estão desligados no Nuvora Desktop (Permitir comandos)');
    return send(res, {ok: true});
  }
  if (route === 'desktop/pair' && method === 'POST') {
    const code = dk.code = {code: String(Math.floor(Math.random() * 1e6)).padStart(6, '0'), expires: Date.now() + 300000};
    // Demo behaviour: someone types the code into Homedroid Desktop a few seconds later and the computer appears (once per code).
    if (ctx.later) ctx.later(() => {
      if (dk.code !== code || dk.computers.some(c => c.id === 'c-demo-pair')) return;
      dk.computers.push({id: 'c-demo-pair', name: 'MacBook Air', os: 'macos', online: true, lastSeen: Date.now()}); dk.code = null;
    }, 9000);
    return send(res, dk.code);
  }
  if (route === 'desktop/computers' && method === 'GET') return send(res, dk.computers);
  if (/^desktop\/computers\/[^/]+$/.test(route) && method === 'DELETE') {
    const id = route.split('/')[2]; if (!dk.computers.some(c => c.id === id)) fail(404, 'Computador desconhecido');
    dk.computers = dk.computers.filter(c => c.id !== id); return send(res, ok);
  }
  return false;
}

// ---- Mail (Stalwart) and the Repetidor de Wi-Fi --------------------------------------------------------------------
// The Mail page's phases follow the module: install Stalwart from Modules (the same job as any app), answer the setup, then it "starts" for
// a few seconds and is ready. Nothing listens, resolves or sends: DNS records and checks are made up from the saved setup.
// Mock-only: POST /api/mail/_mock {phase: not_installed|needs_setup|starting|ready|stopped} and POST /api/repeater/_mock {state, ...} set
// a state directly (the screenshots use them); the real phone has no such routes.
function dashboardPageHelpers() {
  const html = fs.readFileSync(path.join(F.ASSETS, 'dashboard.html'), 'utf8');
  const a = html.indexOf('// ---- Mail and repeater helpers'), b = html.indexOf('// ---- End mail and repeater helpers');
  const ctx = vm.createContext({});
  vm.runInContext(html.slice(a, b) + '\nthis.api = {mailAllErrors, mailFormFrom, mailPemProblem, mailChunks, repeaterName, repeaterPassOk};', ctx);
  return ctx.api;
}
const MAIL_PORT_LIST = [['SMTP: e-mail de outros servidores', 'smtp', 2525, 25], ['Submission (STARTTLS): enviar dos apps de e-mail', 'smtp', 2587, 587], ['Submission sobre TLS: enviar dos apps de e-mail', 'smtp', 4650, 465],
  ['IMAP sobre TLS: ler e-mail nos apps', 'imap', 9930, 993], ['Administração web, JMAP e configuração automática (HTTP simples)', 'http', 8825, 8825]];
const MAIL_MODES = [
  {id: 'direct', title: 'Direto da internet da minha casa', summary: 'Os outros servidores de e-mail conectam ao seu celular pelo roteador. Você redireciona as portas para o celular e sua operadora precisa permitir.',
    needs: ['Redirecionamento de portas do roteador: 25 para 2525, 465 para 4650, 587 para 2587, 993 para 9930', 'Um endereço IP público (sem NAT de operadora), fixo ou mantido atualizado com DNS dinâmico', 'Porta 25 aberta nos dois sentidos. A maioria das operadoras domésticas a bloqueia.']},
  {id: 'relay', title: 'Enviar por um relay (smarthost)', summary: 'O e-mail recebido ainda precisa do seu roteador, mas todo o e-mail enviado passa pelo servidor SMTP de um provedor, o que evita a porta 25 bloqueada e a maioria dos problemas com filtro de spam.',
    needs: ['Uma conta em um serviço SMTP: servidor, porta, nome de usuário e senha', 'O valor de include do SPF que o provedor informar (como spf.provider.com)', 'Redirecionamento de portas para o e-mail recebido, como na entrega direta']},
  {id: 'receive_only', title: 'Só receber, por um servidor pequeno (VPS)', summary: 'Um servidor barato com endereço público recebe e-mail na porta 25 e encaminha para o celular por um link privado, como Tailscale ou um túnel SSH. Nada precisa ser aberto em casa.',
    needs: ['Uma VPS (ou qualquer máquina com endereço público) que encaminha a porta 25 dela para a porta 2525 do celular', 'O endereço público da VPS como endereço do servidor de e-mail, e o nome dela como nome do host', 'Um relay também, se você quiser enviar e-mail']}];
const MAIL_LIMITS = ['A maioria das operadoras de internet doméstica bloqueia a porta 25. Se bloquearem, a entrega direta não funciona: use um relay para enviar e uma VPS para receber.',
  'Celulares atrás de NAT de operadora (muitas conexões móveis e algumas domésticas) não têm endereço público. Nada consegue alcançá-los de fora sem uma VPS ou um túnel.',
  'O DNS reverso (o registro PTR do seu IP) é definido pela sua operadora, não por você. Sem um que combine com o nome do seu servidor de e-mail, os grandes provedores costumam mandar seu e-mail para o spam.',
  'Um IP doméstico costuma estar em listas de spam. Mesmo com tudo perfeito, e-mails para Gmail, Outlook e outros podem cair no spam. Um relay é a solução confiável.',
  'O e-mail só é recebido enquanto o celular está ligado, carregado e conectado. Os outros servidores tentam por alguns dias, depois desistem e devolvem o e-mail.',
  'Nada aqui tem backup por conta própria. Copie os dados de e-mail para fora do celular com regularidade (veja o guia).',
  'O certificado é autoassinado até você instalar um de verdade. Os apps de e-mail pedem para aceitar uma vez.'];
const MAIL_LAN = '192.168.1.23';
const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
const fakeKey = () => { let s = 'MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA'; for (let i = 0; s.length < 392; i++) s += B64[(i * 31 + i * i * 7 + 11) % 64]; return s + 'IDAQAB'; };
function mailState() {
  return {setup: null, readyAt: 0, forced: null, certInstalled: false, accounts: [], password: 'Zq4mT8vN2hKx7RpL',
    log: ['Starting Stalwart 1.2.0', 'Listening on 0.0.0.0:2525 (smtp)', 'Listening on 0.0.0.0:2587 (submission)', 'Listening on 0.0.0.0:4650 (submissions)', 'Listening on 0.0.0.0:9930 (imaps)', 'Listening on 0.0.0.0:8825 (http)']};
}
const mailApp = p => p.apps.find(a => a.def.id === 'stalwart');
function mailPhase(x, p) {
  const app = mailApp(p), m = x.mail;
  if (!app || !app.installed) return 'not_installed';
  if (!m.setup) return 'needs_setup';
  if (m.forced === 'stopped' || !app.enabled) return 'stopped';
  if (m.forced === 'starting' || Date.now() < m.readyAt) return 'starting';
  return 'ready';
}
const mailDemoSetup = () => ({domain: 'example.com', hostname: 'mail.example.com', mode: 'relay', address: '203.0.113.42', spfInclude: ['spf.mailgun.org'], dmarcPolicy: 'none', reportEmail: 'postmaster@example.com',
  relay: {host: 'smtp.mailgun.org', port: 587, username: 'postmaster@mg.example.com', password: 'key-demo-1234', implicitTls: false}});
function mailStatus(x, p) {
  const phase = mailPhase(x, p), m = x.mail, app = mailApp(p), up = phase === 'ready', s = m.setup;
  return {installed: !!app?.installed, enabled: !!app?.enabled, phase, state: up ? 'running' : phase === 'starting' ? 'starting' : 'stopped', version: app?.installed ? '1.2.0' : null,
    setup: s ? {...s, relay: s.relay ? {...s.relay, password: s.relay.password ? '***' : ''} : null} : null,
    admin: s && (up || phase === 'stopped') ? {user: 'admin@' + s.domain, password: m.password, url: `http://${MAIL_LAN}:8825/admin`} : null,
    ports: MAIL_PORT_LIST.map(([name, protocol, local, pub]) => ({name, protocol, local, public: pub, listening: up})), lan: [MAIL_LAN], modes: MAIL_MODES, limits: MAIL_LIMITS.map(text => ({text})),
    log: phase === 'not_installed' || phase === 'needs_setup' ? [] : phase === 'starting' ? m.log.slice(0, 2) : m.log};
}
const zoneTxt = v => { const parts = (v.match(/[\s\S]{1,255}/g) || ['']).map(c => '"' + c.replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"'); return parts.length === 1 ? parts[0] : '(' + parts.join(' ') + ')'; };
function mailRecords(s, dkim) {
  const d = s.domain, h = s.hostname, rel = n => n === d ? '@' : n.endsWith('.' + d) ? n.slice(0, -d.length - 1) : n, out = [];
  const rec = (id, type, name, host, value, o = {}) => out.push({id, type, name, host, value, priority: o.priority ?? null, group: o.group || 'essential', title: o.title, note: o.note, pending: !!o.pending, extra: o.extra ?? null});
  const v4 = /^\d+\.\d+\.\d+\.\d+$/.test(s.address);
  if (h === d || h.endsWith('.' + d)) {
    if (!s.address) rec('address', 'A', h, rel(h), '<seu endereço IP público>', {title: 'Endereço do servidor de e-mail', pending: true, note: 'Digite o endereço IP público da sua casa, ou preencha o endereço na configuração. Se ele muda de vez em quando, use um nome de DNS dinâmico.'});
    else if (v4) rec('address', 'A', h, rel(h), s.address, {title: 'Endereço do servidor de e-mail', note: 'Seu endereço IPv4 público. Precisa continuar o mesmo, ou ser atualizado por DNS dinâmico.'});
    else if (s.address.includes(':')) rec('address', 'AAAA', h, rel(h), s.address, {title: 'Endereço do servidor de e-mail', note: 'Seu endereço IPv6 público.'});
    else if (s.address !== h) rec('address', 'CNAME', h, rel(h), s.address + '.', {title: 'Endereço do servidor de e-mail', note: 'Aponta o nome do servidor de e-mail para seu nome de DNS dinâmico, que mantém seu IP variável atualizado.'});
  }
  rec('mx', 'MX', d, '@', h + '.', {priority: 10, title: `Onde o e-mail de ${d} é entregue`, note: `Diz aos outros servidores de e-mail para entregar o e-mail de @${d} em ${h}.`});
  const sends = s.mode !== 'receive_only' || s.relay, spf = !sends ? 'v=spf1 -all' : ['v=spf1', ...(s.mode === 'direct' ? ['mx', ...(v4 ? ['ip4:' + s.address] : [])] : []), ...s.spfInclude.map(i => 'include:' + i), '~all'].join(' ');
  rec('spf', 'TXT', d, '@', spf, {group: 'authentication', title: `SPF: who may send as ${d}`, note: s.mode === 'relay' && !s.spfInclude.length ? 'Seu provedor de relay vai informar o valor de include: para colocar aqui. Sem ele, o e-mail pode ser rejeitado.' : 'Começa como soft fail (~all). Mude para -all depois que o e-mail estiver fluindo e você conferir os resultados.'});
  if (s.mode === 'direct') rec('spf-helo', 'TXT', h, rel(h), 'v=spf1 a -all', {group: 'authentication', title: 'SPF para o nome do próprio servidor', note: 'Alguns servidores conferem o nome com que este celular se apresenta.'});
  if (!dkim) rec('dkim', 'TXT', `<selector>._domainkey.${d}`, '<selector>._domainkey', 'v=DKIM1; k=rsa; h=sha256; p=<chave feita pelo servidor>', {group: 'authentication', title: 'DKIM: chave de assinatura', pending: true, note: 'Criado quando o servidor de e-mail inicia pela primeira vez. Inicie-o e recarregue esta lista.'});
  else rec('dkim-rsa', 'TXT', `rsa._domainkey.${d}`, 'rsa._domainkey', 'v=DKIM1; k=rsa; h=sha256; p=' + fakeKey(), {group: 'authentication', title: 'DKIM: chave de assinatura', note: 'Chaves longas são divididas em textos de 255 caracteres em um arquivo de zona; a maioria dos painéis de DNS quer o valor inteiro em uma caixa só.'});
  rec('dmarc', 'TXT', '_dmarc.' + d, '_dmarc', `v=DMARC1; p=${s.dmarcPolicy}${s.reportEmail ? '; rua=mailto:' + s.reportEmail : ''}`, {group: 'authentication', title: 'DMARC: o que fazer com e-mail que falhar',
    note: s.dmarcPolicy === 'none' ? 'Começa só observando (p=none). Passe para quarantine, depois reject, quando seu e-mail passar.' : `Receivers will ${s.dmarcPolicy === 'reject' ? 'reject' : 'put in spam'} o e-mail do seu domínio que falhar no SPF e no DKIM.`});
  rec('autoconfig', 'CNAME', 'autoconfig.' + d, 'autoconfig', h + '.', {group: 'optional', title: 'Configuração automática do app de e-mail (Thunderbird)', note: 'Só funciona se a porta 80 alcançar o celular (redirecione 80 para 8825). Caso contrário, pule; configure os apps de e-mail na mão.'});
  rec('autodiscover', 'CNAME', 'autodiscover.' + d, 'autodiscover', h + '.', {group: 'optional', title: 'Configuração automática do app de e-mail (Outlook)', note: 'O Outlook precisa de HTTPS com certificado confiável. Pule, a menos que você tenha instalado um.'});
  rec('srv-imaps', 'SRV', '_imaps._tcp.' + d, '_imaps._tcp', `1 993 ${h}.`, {priority: 0, group: 'optional', title: 'Encontra o servidor IMAP', note: 'Permite que os apps de e-mail encontrem o servidor só pelo endereço. 993 é a porta pública; redirecione-a para 9930.'});
  rec('srv-submissions', 'SRV', '_submissions._tcp.' + d, '_submissions._tcp', `1 465 ${h}.`, {priority: 0, group: 'optional', title: 'Encontra o servidor de envio', note: 'Public port 465, forwarded to 4650.'});
  rec('tlsrpt', 'TXT', '_smtp._tls.' + d, '_smtp._tls', `v=TLSRPTv1; rua=mailto:${s.reportEmail || 'postmaster@' + d}`, {group: 'optional', title: 'Relatórios TLS', pending: !s.reportEmail, note: 'Os outros servidores mandam e-mail para você se não conseguirem entregar com segurança. Precisa de uma caixa que exista.'});
  rec('mta-sts', 'TXT', '_mta-sts.' + d, '_mta-sts', 'v=STSv1; id=1', {group: 'optional', title: 'MTA-STS: exigir entrega criptografada', note: `Só é útil com um certificado HTTPS confiável em mta-sts.${d} (porta 443), que um celular normalmente não consegue obter. Pule, a menos que você tenha isso.`,
    extra: `version: STSv1\nmode: testing\nmx: ${h}\nmax_age: 86400\n`});
  return out.map(r => ({...r, zone: `${r.name}. IN ${r.type} ${r.type === 'TXT' ? zoneTxt(r.value) : r.type === 'MX' || r.type === 'SRV' ? (r.priority ?? 0) + ' ' + r.value : r.value}`, chunks: r.type === 'TXT' ? (r.value.match(/[\s\S]{1,255}/g) || ['']) : null}));
}
function mailDns(x, p) {
  const s = x.mail.setup || fail(409, 'Responda às perguntas de configuração primeiro'), ready = mailPhase(x, p) === 'ready', records = mailRecords(s, ready);
  return {domain: s.domain, hostname: s.hostname, dkimReady: ready, records, zone: records.filter(r => !r.pending && r.group !== 'optional').map(r => r.zone).join('\n'),
    groups: [{id: 'essential', title: 'Necessário para receber e-mail'}, {id: 'authentication', title: 'Necessário para seu e-mail não ser tratado como spam'}, {id: 'optional', title: 'Optional'}]};
}
function mailCheck(x, p) {
  const s = x.mail.setup || fail(409, 'Responda às perguntas de configuração primeiro'), up = mailPhase(x, p) === 'ready', c = [];
  const add = (id, group, title, status, detail, fix = '') => c.push({id, group, title, status, detail, fix});
  if (up) add('server', 'server', 'O servidor de e-mail está em execução', 'ok', 'Stalwart answers on port 8825.'); else add('server', 'server', 'O servidor de e-mail está em execução', 'fail', 'O Stalwart ainda não está respondendo (starting). A primeira inicialização leva um ou dois minutos.', 'Confira se o servidor foi iniciado no app Nuvora e se o módulo do servidor de e-mail está ligado. Veja o registro dele para achar erros.');
  for (const [port, name, pub] of [[2525, 'SMTP', 25], [2587, 'Submission', 587], [4650, 'Submission sobre TLS', 465], [9930, 'IMAP sobre TLS', 993]]) add('port-' + port, 'ports', `${name} on port ${port} (public ${pub})`, up ? 'ok' : 'fail', up ? 'Escutando no celular.' : 'Nada está escutando.', up ? '' : 'Aguarde o servidor terminar de iniciar, ou veja o registro dele.');
  if (x.mail.certInstalled) add('tls', 'tls', 'Certificado na porta IMAP', 'ok', `Issued for ${s.hostname}, valid until 2027-02-14.`);
  else add('tls', 'tls', 'Certificado na porta IMAP', 'warn', 'Autoassinado. Os apps de e-mail vão pedir para você confiar nele, e os outros servidores de e-mail não conseguem verificá-lo (a maioria aceita).', `Instale um certificado para ${s.hostname} pelo formulário de certificado da página de E-mail.`);
  if (s.mode === 'direct') add('out25', 'network', 'Enviando direto (porta 25 de saída)', 'fail', 'A porta 25 está bloqueada ou inalcançável daqui. A maioria das operadoras domésticas faz isso.', 'Use "Enviar por um relay" na configuração. Receber e-mail ainda pode funcionar.');
  if (s.relay) add('relay', 'network', `Relay ${s.relay.host}:${s.relay.port}`, 'ok', 'The relay\'s server answers.');
  add('public-ip', 'network', 'Endereço público', 'info', 'A internet vê a conexão deste celular como 203.0.113.42.', 'Se o endereço WAN do seu roteador for diferente de 203.0.113.42 (ou começar com 100.64 a 100.127), sua operadora compartilha endereços entre clientes (CGNAT) e o e-mail recebido não consegue chegar até você.');
  if (s.mode === 'receive_only') add('host-ip', 'network', `${s.hostname} address`, 'info', `No modo só receber, ${s.hostname} deve levar à sua VPS: 198.51.100.20.`);
  else if (s.address === '203.0.113.42') add('host-ip', 'network', `${s.hostname} aponta para esta conexão`, 'ok', `${s.hostname} leads to 203.0.113.42.`);
  else add('host-ip', 'network', `${s.hostname} aponta para esta conexão`, 'fail', `${s.hostname} has no address in DNS yet.`, 'Adicione o registro de endereço da lista de DNS.');
  if (s.mode === 'direct') add('ptr', 'network', 'Reverse DNS (PTR) of 203.0.113.42', 'warn', 'Nenhum DNS reverso está definido. Grandes provedores de e-mail podem rejeitar seu e-mail ou jogá-lo no spam.', `Peça à sua operadora para definir o registro PTR de 203.0.113.42 como ${s.hostname}. Só ela pode.`);
  for (const r of mailRecords(s, up)) {
    const title = `${r.type} ${r.name}`, opt = r.group === 'optional';
    if (r.pending) add('dns-' + r.id, 'dns', title, opt ? 'info' : 'warn', 'Ainda não está pronto: ' + r.note);
    else if (r.id === 'mx') add('dns-mx', 'dns', title, 'fail', 'Ainda não encontrado. Mudanças de DNS podem levar de alguns minutos a algumas horas para aparecer.', 'Adicione o registro da lista de DNS.');
    else if (r.id === 'spf') add('dns-spf', 'dns', title, 'warn', 'Existe um registro SPF, mas ele difere do sugerido. Tudo bem, se você mudou de propósito; deve existir só um registro SPF.', 'Compare com o registro sugerido.');
    else if (opt) add('dns-' + r.id, 'dns', title, 'info', 'Ainda não encontrado. Mudanças de DNS podem levar de alguns minutos a algumas horas para aparecer.');
    else add('dns-' + r.id, 'dns', title, 'ok', 'Encontrado, e confere.');
  }
  const n = k => c.filter(i => i.status === k).length;
  return {checks: c, summary: {ok: n('ok'), warn: n('warn'), fail: n('fail')}, note: 'Estas verificações rodam a partir do celular. Se a internet consegue alcançá-lo só dá para testar de fora: envie uma mensagem para este domínio da caixa de outro provedor.'};
}
function mailClients(x, user) {
  const s = x.mail.setup || fail(409, 'Responda às perguntas de configuração primeiro'), name = (user.includes('@') ? user.split('@')[0] : user).trim().toLowerCase(), email = (/^[a-z0-9]([a-z0-9._-]{0,62}[a-z0-9])?$/.test(name) ? name : 'you') + '@' + s.domain;
  const server = (host, imap, tls, start) => ({incoming: {protocol: 'IMAP', server: host, port: imap, security: 'SSL/TLS', authentication: 'Senha normal', username: email},
    outgoing: {protocol: 'SMTP', server: host, port: tls, security: 'SSL/TLS', authentication: 'Senha normal', username: email, alternative: {port: start, security: 'STARTTLS'}}});
  return {email, away: {...server(s.hostname, 993, 465, 587), when: 'De qualquer lugar, depois que o roteador redirecionar 993, 465 e 587 para o celular.'}, home: {...server(MAIL_LAN, 9930, 4650, 2587), when: 'No Wi-Fi da sua casa, direto para o celular. Sem precisar configurar o roteador.'},
    webAdmin: `http://${MAIL_LAN}:8825/admin`, jmap: `http://${MAIL_LAN}:8825/jmap/session`,
    certificate: 'O servidor de e-mail começa com um certificado autoassinado. Seu app de e-mail vai avisar uma vez; aceite, ou instale seu próprio certificado (veja o guia).',
    steps: ['Adicione uma conta do tipo IMAP (não Gmail nem Exchange).', `Recebimento: o servidor e a porta acima, segurança SSL/TLS, nome de usuário ${email}.`, 'Envio: o mesmo nome de usuário e senha, segurança SSL/TLS (ou STARTTLS na porta alternativa).', 'Aceite o aviso de certificado, se aparecer.']};
}
const mailPassword = () => Array.from({length: 16}, () => B64[crypto.randomInt(52 + 10)]).join('');
function mailRoute(x, p, rest, method, b, res, send, ctx) {
  const m = x.mail, H = x.pageHelpers, phase = () => mailPhase(x, p), one = rest.join('/');
  if (one === '' && method === 'GET') return send(res, mailStatus(x, p));
  if (one === '_mock' && method === 'POST') {
    const app = mailApp(p), ph = b.phase;
    if (!['not_installed', 'needs_setup', 'starting', 'ready', 'stopped'].includes(ph)) fail(400, 'Unknown phase');
    if (ph === 'not_installed') { app.installed = app.enabled = false; m.setup = null; } else { app.installed = app.enabled = true; if (ph === 'needs_setup') m.setup = null; else if (!m.setup) m.setup = b.setup || mailDemoSetup(); }
    if (m.setup && b.setup) m.setup = b.setup;
    m.forced = ph === 'starting' || ph === 'stopped' ? ph : null; m.readyAt = 0; m.certInstalled = false;
    if (m.setup && !m.accounts.length) m.accounts = [{id: 'd0a1', name: 'admin', email: 'admin@' + m.setup.domain, admin: true}, {id: 'a17c', name: 'alice', email: 'alice@' + m.setup.domain, admin: false}, {id: 'b29f', name: 'bob', email: 'bob@' + m.setup.domain, admin: false}];
    return send(res, mailStatus(x, p));
  }
  if (one === 'setup' && method === 'POST') {
    if (phase() === 'not_installed') fail(409, 'Instale primeiro o servidor de e-mail (Stalwart) em Módulos');
    const old = m.setup, relay = b.relay && String(b.relay.host || '').trim() ? {...b.relay} : null;
    if (relay && (!relay.password || relay.password === '***')) relay.password = old?.relay?.password || '';
    const body = {domain: String(b.domain || ''), hostname: String(b.hostname || ''), mode: b.mode, address: b.address || '', spfInclude: b.spfInclude || [], dmarcPolicy: b.dmarcPolicy || 'none', reportEmail: b.reportEmail || '', relay};
    const errs = H.mailAllErrors(H.mailFormFrom({...body, hostname: body.hostname || 'mail.' + body.domain}));
    if (!errs.valid) fail(400, Object.values(errs.steps.find(s => Object.keys(s).length))[0]);
    const first = !old;
    m.setup = {...body, domain: body.domain.trim().toLowerCase(), hostname: (body.hostname || 'mail.' + body.domain).trim().toLowerCase()};
    m.forced = null; m.readyAt = Date.now() + (first ? 4500 : 2500);
    return send(res, mailStatus(x, p));
  }
  if (one === 'dns' && method === 'GET') return send(res, mailDns(x, p));
  if (one === 'check' && method === 'POST') return new Promise(done => setTimeout(() => { try { done(send(res, mailCheck(x, p))); } catch (e) { done(send(res, {error: e.message}, e.code || 500)); } }, 900));
  if (one === 'clients' && method === 'GET') return send(res, mailClients(x, ctx.url.searchParams.get('user') || ''));
  if (rest[0] === 'accounts') {
    if (phase() !== 'ready') fail(409, 'O servidor de e-mail não está em execução');
    if (rest.length === 1 && method === 'GET') return send(res, {accounts: m.accounts.map(a => ({id: a.id, name: a.name, email: a.email, admin: a.admin}))});
    if (rest.length === 1 && method === 'POST') {
      const name = String(b.name || '').trim().toLowerCase(), pw = String(b.password || '');
      if (!/^[a-z0-9]([a-z0-9._-]{0,62}[a-z0-9])?$/.test(name)) fail(400, 'Use letras, dígitos, pontos, hífens ou sublinhados no nome, como alice');
      if (pw && (pw.length < 8 || pw.length > 128)) fail(400, 'A senha precisa ter de 8 a 128 caracteres');
      if (m.accounts.some(a => a.name === name)) fail(409, `${name}@${m.setup.domain} already exists`);
      const a = {id: hex(8), name, email: `${name}@${m.setup.domain}`, admin: false}; m.accounts.push(a);
      return send(res, {id: a.id, email: a.email, password: pw || mailPassword(), generated: !pw});
    }
    const acct = m.accounts.find(a => a.id === rest[1]);
    if (rest.length === 3 && rest[2] === 'password' && method === 'POST') {
      if (!acct) fail(404, 'Conta não encontrada');
      const pw = String(b.password || ''); if (pw && (pw.length < 8 || pw.length > 128)) fail(400, 'A senha precisa ter de 8 a 128 caracteres');
      return send(res, {password: pw || mailPassword(), generated: !pw});
    }
    if (rest.length === 2 && method === 'DELETE') {
      if (!acct) fail(404, 'Conta não encontrada'); if (acct.admin) fail(409, 'A conta de administrador não pode ser apagada aqui');
      m.accounts = m.accounts.filter(a => a !== acct); return send(res, ok);
    }
    return false;
  }
  if (one === 'certificate' && method === 'POST') {
    const problem = H.mailPemProblem(b.certificate, b.privateKey); if (problem) fail(400, problem);
    m.certInstalled = true; m.readyAt = Date.now() + 2000; return send(res, ok);
  }
  return false;
}

const RP_INSTRUCTIONS = (addr, ssid, pass) => {
  const pac = `http://${addr}:8283/proxy.pac`, join = `Entre na rede Wi-Fi "${ssid}" com a senha mostrada aqui (ou escaneie o QR code dela).`, os = (name, ...steps) => ({os: name, steps});
  return [os('Android', join, 'Configurações de Wi-Fi: toque na rede (ou na engrenagem ao lado dela) > Avançado > Proxy > Manual.', `Nome do host do proxy ${addr}, porta 8282. Salvar. (Ou escolha configuração automática de proxy e digite ${pac}.)`, 'If Android says "no internet", choose to stay connected.'),
    os('iPhone and iPad', join, 'Ajustes > Wi-Fi > o (i) ao lado da rede > Configurar Proxy > Manual.', `Servidor ${addr}, porta 8282, autenticação desligada. (Ou escolha Automático e digite ${pac}.)`, 'Toque em Salvar. Se o iOS oferecer sair de uma rede sem internet, fique.'),
    os('Windows 11', join, 'Configurações > Rede e internet > Proxy.', `Em Configuração manual de proxy, Configurar: ligado, endereço ${addr}, porta 8282, Salvar.`, `Ou ative "Usar script de configuração", endereço do script ${pac}, e Salvar.`),
    os('macOS', join, 'Ajustes do Sistema > Rede > Wi-Fi > Detalhes > Proxies.', `Ative Proxy Web (HTTP) e Proxy Web Seguro (HTTPS): servidor ${addr}, porta 8282. Ou ative a Configuração Automática de Proxy com a URL ${pac}.`, 'Clique em OK e depois em Aplicar.'),
    os('Linux (GNOME)', join, `Settings > Network > Network Proxy > Manual: HTTP and HTTPS proxy ${addr} port 8282; Socks host ${addr} port 8284.`, `Ou Automático, com URL de configuração ${pac}.`),
    os('Linha de comando e apps com configuração própria', `export http_proxy=http://${addr}:8282 https_proxy=http://${addr}:8282`, `curl --socks5-hostname ${addr}:8284 https://example.com`, 'Firefox: Settings > Network Settings > Manual proxy, or SOCKS Host ' + addr + ' porta 8284 com SOCKS v5 e "Proxy DNS ao usar SOCKS v5" ligado.')];
};
function repeaterState() {
  return {enabled: false, state: 'off', message: '', name: 'DIRECT-hd-Homedroid', passphrase: 'k3Fm-9tQw-Zx7R', band: 'auto', allowLan: false, permission: true, supported: true, stationKept: true,
    clients: [], traffic: {bytesUp: 0, bytesDown: 0, connections: 0, totalConnections: 0}, timer: null};
}
const escapeWifi = s => s.replace(/([\;,:"])/g, '\\$1');
function repeaterJson(x) {
  const r = x.repeater, running = r.state === 'running', addr = running ? '192.168.49.1' : '';
  if (running) { const t = r.traffic, n = r.clients.length; t.bytesUp += n * (30000 + crypto.randomInt(90000)); t.bytesDown += n * (200000 + crypto.randomInt(900000)); t.connections = n ? 3 + crypto.randomInt(9) : 0; t.totalConnections += n ? crypto.randomInt(6) : 0; }
  return {enabled: r.enabled, state: r.state, message: r.message, supported: r.supported, permission: {granted: r.permission, name: 'NEARBY_WIFI_DEVICES', label: 'Aparelhos próximos'},
    network: {name: r.name, passphrase: r.passphrase, band: r.band, interface: running ? 'p2p-wlan0-0' : '', address: addr}, wifiQr: `WIFI:T:WPA;S:${escapeWifi(r.name)};P:${escapeWifi(r.passphrase)};;`,
    clients: {count: running ? r.clients.length : 0, devices: running ? r.clients : []}, traffic: {...r.traffic},
    proxy: {http: `${addr}:8282`, socks: `${addr}:8284`, pac: `http://${addr}:8283/proxy.pac`, allowLan: r.allowLan},
    concurrent: {stationKept: running ? r.stationKept : null, note: !running || r.stationKept === null ? 'Se o celular consegue continuar no Wi-Fi enquanto hospeda é verificado alguns segundos depois que a rede inicia.'
      : r.stationKept ? 'O celular continuou conectado ao próprio Wi-Fi enquanto hospedava a rede.' : 'The phone\'s own Wi-Fi dropped when the network started: this phone can\'t do both at once, so it has no internet source other than mobile data.'},
    instructions: RP_INSTRUCTIONS(addr || '192.168.49.1', r.name, r.passphrase),
    limits: ['Só apps que seguem as configurações de proxy do aparelho são carregados. Muitos jogos, VoIP e apps de streaming as ignoram.', 'O TCP passa pelo proxy HTTP ou SOCKS5. O UDP (alguns jogos, chamadas, QUIC) só funciona em apps que falam SOCKS5 UDP.',
      'A velocidade é limitada ao que o Wi-Fi Direct e o único rádio do celular conseguem compartilhar com o Wi-Fi dele mesmo; espere uma fração da velocidade da linha.', 'O rádio e a bateria do celular trabalham mais: mantenha-o carregando.']};
}
function repeaterRoute(x, rest, method, b, res, send, ctx) {
  const r = x.repeater, H = x.pageHelpers, later = ctx.later;
  if (rest[0] === '_mock' && method === 'POST') {
    const {state, clients, ...more} = b; Object.assign(r, more);
    if (state) { r.state = state; r.enabled = !['off', 'unsupported'].includes(state); r.message = {needs_permission: 'Allow "Aparelhos próximos" in the Homedroid app (Settings, Repetidor de Wi-Fi) so the phone can create the network.', unsupported: 'Este celular doesn\'t support Wi-Fi Direct, which the repeater needs.',
      error: 'O Android não conseguiu criar a rede. Confira se o Wi-Fi está ligado.', waiting: 'O Android fechou a rede Wi-Fi (o Wi-Fi foi desligado, ou outro app pegou o Wi-Fi Direct).', starting: 'Criando a rede Wi-Fi…'}[state] || ''; if (state === 'unsupported') r.supported = false; if (state === 'needs_permission') r.permission = false; }
    if (clients !== undefined) r.clients = clients; else if (state === 'running') r.clients = [{name: 'Sudipta\'s Pixel 7', mac: '9a:3f:21:c4:7b:08'}, {name: 'MacBook Air', mac: '4e:11:b9:60:d2:5c'}];
    if (state === 'off' || state === 'running') r.traffic = {bytesUp: 0, bytesDown: 0, connections: 0, totalConnections: 0};
    return send(res, repeaterJson(x));
  }
  if (rest.length) return false;
  if (method === 'GET') return send(res, repeaterJson(x));
  if (method !== 'POST') fail(405, 'Só GET ou POST');
  if (['name', 'passphrase', 'band', 'allowLan'].some(k => k in b) || b.regenerate) {
    const pass = b.regenerate ? Array.from({length: 3}, () => Array.from({length: 4}, () => 'abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789'[crypto.randomInt(54)]).join('')).join('-') : ('passphrase' in b && b.passphrase ? b.passphrase : null);
    if (pass && !H.repeaterPassOk(pass)) fail(400, 'A senha precisa ter de 8 a 63 letras, dígitos ou símbolos');
    if ('band' in b && !['', 'auto', '2.4', '5'].includes(String(b.band).toLowerCase())) fail(400, 'A banda deve ser auto, 2.4 ou 5');
    if ('name' in b) r.name = H.repeaterName(b.name); if (pass) r.passphrase = pass; if ('band' in b) r.band = b.band || 'auto'; if ('allowLan' in b) r.allowLan = !!b.allowLan;
  }
  if ('enabled' in b) {
    clearTimeout(r.timer);
    if (b.enabled) {
      r.enabled = true;
      if (!r.supported) { r.state = 'unsupported'; fail(409, 'Este celular doesn\'t support Wi-Fi Direct, which the repeater needs.'); }
      if (!r.permission) { r.state = 'needs_permission'; fail(409, 'Allow "Aparelhos próximos" in the Homedroid app (Settings, Repetidor de Wi-Fi) so the phone can create the network.'); }
      r.state = 'starting'; r.message = 'Criando a rede Wi-Fi…';
      r.timer = later(() => { r.state = 'running'; r.message = ''; r.traffic = {bytesUp: 0, bytesDown: 0, connections: 0, totalConnections: 0}; r.clients = [{name: 'Sudipta\'s Pixel 7', mac: '9a:3f:21:c4:7b:08'}, {name: 'MacBook Air', mac: '4e:11:b9:60:d2:5c'}]; }, 1500);
    } else { r.enabled = false; r.state = 'off'; r.message = ''; r.clients = []; }
  }
  return send(res, repeaterJson(x));
}

function createExtras() {
  return {docs: docState(), domains: domainsState(), domainsError: null, verifyTries: {}, logs: logsState(), ddns: ddnsState(), firewall: [{action: 'allow', cidr: '192.168.0.0/16', scope: 'all', note: 'Home network'}, {action: 'deny', cidr: '203.0.113.0/24', scope: 'web', note: 'Scanner'}],
    mcp: mcpState(), runs: {}, desktop: desktopState(), helpers: dashboardHelpers(), pageHelpers: dashboardPageHelpers(), mail: mailState(), repeater: repeaterState()};
}
/** Handles a console-page request, or returns false. [s] is the path after /api/ (node prefix removed). */
function route(x, p, s, method, b, raw, url, res, send, ctx) {
  const area = s[0], rest = s.slice(1);
  if (area === 'db') return dbRoute(x, rest, method, b, url, res, send);
  if (area === 'docs') return docsRoute(x, rest, method, b, url, res, send);
  if (area === 'domains') return domainsRoute(x, rest, method, b, url, res, send);
  if (area === 'ddns') {
    if (method === 'GET' && !rest.length) return send(res, {entries: x.ddns.map(pub)});
    if (method === 'POST' && !rest.length) return send(res, ddnsUpsert(x, b));
    if (method === 'POST' && rest[1] === 'update') { const e = need(x.ddns.find(v => v.id === rest[0]), 'Entrada não encontrada'); Object.assign(e, {ip: '203.0.113.42', lastUpdate: Date.now(), lastCheck: Date.now(), result: 'ok', error: null}); return send(res, pub(e)); }
    if (method === 'DELETE' && rest.length === 1) { need(x.ddns.find(v => v.id === rest[0]), 'Entrada não encontrada'); x.ddns = x.ddns.filter(v => v.id !== rest[0]); return send(res, ok); }
    return false;
  }
  if (area === 'firewall') return firewallRoute(x, rest, method, b, res, send);
  if (area === 'mcp') { x.auditLimit = url.searchParams.get('limit'); return mcpRoute(x, p, rest, method, b, res, send); }
  if (area === 'deploys' && s.length >= 3 && ['settings', 'token', 'upload', 'pipeline', 'runs'].includes(s[2])) return deployExtras(x, p, s, method, b, raw, url, res, send, ctx.later, ctx.stepMs);
  if (area === 'mail') return mailRoute(x, p, rest, method, b, res, send, {...ctx, url});
  if (area === 'repeater') return repeaterRoute(x, rest, method, b, res, send, ctx);
  if (area === 'macropads' || area === 'desktop') return macroRoute(x, x.helpers, s.join('/'), method, b, res, send, raw, url, ctx);
  return false;
}
module.exports = {createExtras, route, DB_SPECS, starterDeck};
