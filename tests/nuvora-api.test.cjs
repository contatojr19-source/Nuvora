'use strict';
/**
 * Testes da API Nuvora (M3) contra o mock Node (tests/dashboard-mock/nuvora.cjs),
 * modelados no tests/dashboard-mock.test.cjs: só built-ins do Node, um servidor
 * novo por teste (o estado do mock é em memória e o rate limiting é por servidor).
 * Cobre o desenho §5: setup, login, offset, acesso cruzado, quota e lixeira.
 */
const {test} = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const {createMockServer} = require('./dashboard-mock/server.cjs');

const sha256 = s => crypto.createHash('sha256').update(s).digest('hex');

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
    try { data = JSON.parse(text); } catch { /* 204/HEAD não têm corpo */ }
    return {status: res.status, data, text, headers: res.headers};
  };
  const sessionCookie = res => {
    const cookies = res.headers.getSetCookie?.() || [];
    const found = cookies.find(c => c.startsWith('nuvora_session='));
    return found ? found.split(';')[0] : null;
  };
  const setCookieHeader = res => {
    const cookies = res.headers.getSetCookie?.() || [];
    return cookies.find(c => c.startsWith('nuvora_session=')) || null;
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
  async function inviteMember(adminCookie, {email = 'member@nuvora.local', quotaBytes} = {}) {
    const invite = await api('/api/nuvora/invites', {method: 'POST', body: {email, ...(quotaBytes !== undefined ? {quotaBytes} : {})}, cookie: adminCookie});
    assert.equal(invite.status, 201, JSON.stringify(invite.data));
    const token = new URL(invite.data.link, base).searchParams.get('token');
    const accept = await api(`/api/nuvora/invites/${invite.data.id}/accept`, {method: 'POST', body: {token, name: 'Membro', password: 'member-password-123'}});
    assert.equal(accept.status, 201, JSON.stringify(accept.data));
    return {memberId: accept.data.userId, cookie: sessionCookie(accept), invite};
  }
  async function uploadFile(cookie, {filename = 'foto.jpg', content = Buffer.from('hello-nuvora'), parentId, sha256: hash} = {}) {
    const create = await api('/api/nuvora/upload/create', {method: 'POST', body: {filename, parentId, totalBytes: content.length, ...(hash ? {sha256: hash} : {})}, cookie});
    assert.equal(create.status, 201, JSON.stringify(create.data));
    const uploadId = create.data.uploadId;
    const patch = await fetch(`${base}/api/nuvora/upload/${uploadId}`, {method: 'PATCH', headers: {'X-Homedroid-Request': '1', Cookie: cookie, 'Upload-Offset': '0', 'Content-Type': 'application/offset+octet-stream'}, body: content});
    assert.equal(patch.status, 204, `PATCH ${patch.status}`);
    assert.equal(patch.headers.get('upload-offset'), String(content.length));
    const complete = await api(`/api/nuvora/upload/${uploadId}/complete`, {method: 'POST', cookie});
    assert.equal(complete.status, 201, JSON.stringify(complete.data));
    return {fileId: complete.data.fileId, uploadId, complete: complete.data};
  }
  return {base, server, api, sessionCookie, setCookieHeader, setupAdmin, inviteMember, uploadFile, logs};
}

test('status shows setup pending with volumes, and /nuvora serves setup.html', async t => {
  const f = await fixture(t);
  const status = await f.api('/api/nuvora/status');
  assert.equal(status.status, 200);
  assert.equal(status.data.setupDone, false);
  assert.equal(status.data.model, 'MXQ 5G');
  assert.equal(status.data.volumes[0].uuid, '1234-ABCD');
  assert.equal(status.data.volumes[0].filesystem, 'exfat');
  const page = await fetch(`${f.base}/nuvora`);
  assert.equal(page.status, 200);
  assert.match(await page.text(), /Configuração do Nuvora/);
  const setupPage = await fetch(`${f.base}/nuvora/setup.html`);
  assert.equal(setupPage.status, 200);
  assert.equal((await fetch(`${f.base}/nuvora/index.html`)).status, 404);
});

test('setup validates the payload before creating the admin', async t => {
  const f = await fixture(t);
  const base = {name: 'Zé Admin', email: 'admin@nuvora.local', password: 'admin-password-123', confirmPassword: 'admin-password-123', hdRoot: '1234-ABCD'};
  const mismatch = await f.api('/api/nuvora/setup', {method: 'POST', body: {...base, confirmPassword: 'other'}});
  assert.equal(mismatch.status, 400);
  assert.equal(mismatch.data.code, 'PASSWORD_MISMATCH');
  const short = await f.api('/api/nuvora/setup', {method: 'POST', body: {...base, password: 'short', confirmPassword: 'short'}});
  assert.equal(short.status, 400);
  const drive = await f.api('/api/nuvora/setup', {method: 'POST', body: {...base, hdRoot: 'NOPE-0000'}});
  assert.equal(drive.status, 400);
  const ok = await f.api('/api/nuvora/setup', {method: 'POST', body: base});
  assert.equal(ok.status, 201);
  assert.equal(ok.data.ok, true);
  assert.match(ok.data.userId, /^[0-9a-f-]{36}$/);
  const status = await f.api('/api/nuvora/status');
  assert.equal(status.data.setupDone, true);
  assert.deepEqual(status.data.volumes, []);
  const loginPage = await fetch(`${f.base}/nuvora`);
  assert.equal(loginPage.status, 200);
  assert.match(await loginPage.text(), /Entre na sua nuvem familiar/);
});

test('second setup is rejected with SETUP_DONE', async t => {
  const f = await fixture(t);
  await f.setupAdmin();
  const again = await f.api('/api/nuvora/setup', {method: 'POST', body: {
    name: 'Outro', email: 'outro@nuvora.local', password: 'admin-password-123',
    confirmPassword: 'admin-password-123', hdRoot: '1234-ABCD',
  }});
  assert.equal(again.status, 409);
  assert.equal(again.data.code, 'SETUP_DONE');
});

test('login is generic for unknown email and wrong password, and sets the session cookie', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const wrong = await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'admin@nuvora.local', password: 'nope-nope-nope'}});
  assert.equal(wrong.status, 401);
  assert.equal(wrong.data.code, 'INVALID_CREDENTIALS');
  const unknown = await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'nobody@nuvora.local', password: 'nope-nope-nope'}});
  assert.equal(unknown.status, 401);
  assert.deepEqual({error: unknown.data.error, code: unknown.data.code}, {error: wrong.data.error, code: wrong.data.code});
  const login = await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'admin@nuvora.local', password: 'admin-password-123'}});
  assert.equal(login.status, 200);
  assert.equal(login.data.user.email, 'admin@nuvora.local');
  assert.equal(login.data.user.role, 'admin');
  assert.match(f.setCookieHeader(login), /Path=\/api\/nuvora/);
  assert.match(f.setCookieHeader(login), /HttpOnly/);
  assert.match(f.setCookieHeader(login), /SameSite=Strict/);
  const me = await f.api('/api/nuvora/me', {cookie});
  assert.equal(me.status, 200);
  assert.equal(me.data.quotaBytes, 0);
  assert.equal((await f.api('/api/nuvora/me')).status, 401);
  const bearer = await f.api('/api/nuvora/me', {bearer: cookie.split('=')[1]});
  assert.equal(bearer.status, 200);
});

test('CSRF: state-changing calls without the header or Bearer are rejected', async t => {
  const f = await fixture(t);
  await f.setupAdmin();
  const noHeader = await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'admin@nuvora.local', password: 'admin-password-123'}, csrf: false});
  assert.equal(noHeader.status, 403);
  assert.equal(noHeader.data.code, 'FORBIDDEN');
  // GET passa sem o header (só leitura), como no AuthSecurity.browserAllowed.
  assert.equal((await f.api('/api/nuvora/status', {csrf: false})).status, 200);
});

test('repeated failed logins are rate limited with 429 and Retry-After', async t => {
  const f = await fixture(t);
  await f.setupAdmin();
  for (let i = 0; i < 5; i++) {
    const attempt = await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'admin@nuvora.local', password: 'wrong-password'}});
    assert.equal(attempt.status, 401, `attempt ${i + 1}`);
  }
  const limited = await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'admin@nuvora.local', password: 'admin-password-123'}});
  assert.equal(limited.status, 429);
  assert.equal(limited.data.code, 'RATE_LIMITED');
  assert.equal(typeof limited.data.retryAfter, 'number');
  assert.ok(limited.data.retryAfter > 0);
  assert.equal(limited.headers.get('retry-after'), String(limited.data.retryAfter));
});

test('upload flow: create, PATCH, HEAD resume, complete, download with Range', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const content = Buffer.from('hello-nuvora');
  const create = await f.api('/api/nuvora/upload/create', {method: 'POST', body: {filename: 'foto.jpg', totalBytes: content.length, sha256: sha256(content)}, cookie});
  assert.equal(create.status, 201);
  assert.equal(create.data.offset, 0);
  assert.equal(create.headers.get('tus-resumable'), '1.0.0');
  const uploadId = create.data.uploadId;
  const first = await fetch(`${f.base}/api/nuvora/upload/${uploadId}`, {method: 'PATCH', headers: {'X-Homedroid-Request': '1', Cookie: cookie, 'Upload-Offset': '0', 'Content-Type': 'application/offset+octet-stream'}, body: content.subarray(0, 5)});
  assert.equal(first.status, 204);
  assert.equal(first.headers.get('upload-offset'), '5');
  const head = await fetch(`${f.base}/api/nuvora/upload/${uploadId}`, {method: 'HEAD', headers: {'X-Homedroid-Request': '1', Cookie: cookie}});
  assert.equal(head.status, 200);
  assert.equal(head.headers.get('upload-offset'), '5');
  assert.equal(head.headers.get('upload-length'), String(content.length));
  const rest = await fetch(`${f.base}/api/nuvora/upload/${uploadId}`, {method: 'PATCH', headers: {'X-Homedroid-Request': '1', Cookie: cookie, 'Upload-Offset': '5', 'Content-Type': 'application/offset+octet-stream'}, body: content.subarray(5)});
  assert.equal(rest.status, 204);
  assert.equal(rest.headers.get('upload-offset'), String(content.length));
  const complete = await f.api(`/api/nuvora/upload/${uploadId}/complete`, {method: 'POST', cookie});
  assert.equal(complete.status, 201);
  assert.equal(complete.data.fileId.length, 36);
  const fileId = complete.data.fileId;
  const meta = await f.api(`/api/nuvora/files/${fileId}`, {cookie});
  assert.equal(meta.status, 200);
  assert.equal(meta.data.name, 'foto.jpg');
  assert.equal(meta.data.sizeBytes, content.length);
  assert.equal(meta.data.sha256, sha256(content));
  assert.equal(meta.data.downloadUrl, `/api/nuvora/files/${fileId}/download`);
  const full = await fetch(`${f.base}/api/nuvora/files/${fileId}/download`, {headers: {Cookie: cookie}});
  assert.equal(full.status, 200);
  assert.equal(await full.text(), 'hello-nuvora');
  const range = await fetch(`${f.base}/api/nuvora/files/${fileId}/download`, {headers: {Cookie: cookie, Range: 'bytes=0-4'}});
  assert.equal(range.status, 206);
  assert.equal(range.headers.get('content-range'), `bytes 0-4/${content.length}`);
  assert.equal(await range.text(), 'hello');
  const badRange = await fetch(`${f.base}/api/nuvora/files/${fileId}/download`, {headers: {Cookie: cookie, Range: `bytes=${content.length}-`}});
  assert.equal(badRange.status, 416);
});

test('PATCH with a stale offset is a 409 with the server offset', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const content = Buffer.from('0123456789');
  const create = await f.api('/api/nuvora/upload/create', {method: 'POST', body: {filename: 'a.bin', totalBytes: content.length}, cookie});
  const uploadId = create.data.uploadId;
  const patch = async offset => fetch(`${f.base}/api/nuvora/upload/${uploadId}`, {method: 'PATCH', headers: {'X-Homedroid-Request': '1', Cookie: cookie, 'Upload-Offset': String(offset), 'Content-Type': 'application/offset+octet-stream'}, body: content.subarray(0, 4)});
  assert.equal((await patch(0)).status, 204);
  const stale = await patch(0);
  assert.equal(stale.status, 409);
  assert.equal(stale.headers.get('upload-offset'), '4');
  const staleBody = await stale.json();
  assert.equal(staleBody.code, 'OFFSET_MISMATCH');
  const ahead = await patch(9);
  assert.equal(ahead.status, 409);
  assert.equal((await ahead.json()).code, 'OFFSET_MISMATCH');
  const head = await fetch(`${f.base}/api/nuvora/upload/${uploadId}`, {method: 'HEAD', headers: {'X-Homedroid-Request': '1', Cookie: cookie}});
  assert.equal(head.headers.get('upload-offset'), '4');
});

test('cross-account access is indistinguishable from não encontrado', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  const {fileId} = await f.uploadFile(admin.cookie);
  const missingId = crypto.randomUUID();
  // O membro não vê o arquivo do admin — igual a um id inexistente.
  const asMember = await f.api(`/api/nuvora/files/${fileId}`, {cookie: member.cookie});
  assert.equal(asMember.status, 404);
  assert.equal(asMember.data.code, 'NOT_FOUND');
  const asMissing = await f.api(`/api/nuvora/files/${missingId}`, {cookie: member.cookie});
  assert.equal(asMissing.status, 404);
  assert.deepEqual({error: asMember.data.error, code: asMember.data.code}, {error: asMissing.data.error, code: asMissing.data.code});
  const download = await fetch(`${f.base}/api/nuvora/files/${fileId}/download`, {headers: {Cookie: member.cookie}});
  assert.equal(download.status, 404);
  // E o admin não lê o arquivo privado do membro.
  const folder = await f.api('/api/nuvora/files/mkdir', {method: 'POST', body: {name: 'segredo'}, cookie: member.cookie});
  assert.equal(folder.status, 201);
  const asAdmin = await f.api(`/api/nuvora/files/${folder.data.id}`, {cookie: admin.cookie});
  assert.equal(asAdmin.status, 404);
  assert.equal(asAdmin.data.code, 'NOT_FOUND');
  // Mas o membro vê os próprios arquivos.
  assert.equal((await f.api(`/api/nuvora/files/${folder.data.id}`, {cookie: member.cookie})).status, 200);
});

test('quota is enforced at upload create', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie, {quotaBytes: 100});
  const big = await f.api('/api/nuvora/upload/create', {method: 'POST', body: {filename: 'big.bin', totalBytes: 200}, cookie: member.cookie});
  assert.equal(big.status, 413);
  assert.equal(big.data.code, 'QUOTA_EXCEEDED');
  const small = await f.api('/api/nuvora/upload/create', {method: 'POST', body: {filename: 'small.bin', totalBytes: 50}, cookie: member.cookie});
  assert.equal(small.status, 201);
  const content = Buffer.alloc(50, 7);
  const patch = await fetch(`${f.base}/api/nuvora/upload/${small.data.uploadId}`, {method: 'PATCH', headers: {'X-Homedroid-Request': '1', Cookie: member.cookie, 'Upload-Offset': '0', 'Content-Type': 'application/offset+octet-stream'}, body: content});
  assert.equal(patch.status, 204);
  assert.equal((await f.api(`/api/nuvora/upload/${small.data.uploadId}/complete`, {method: 'POST', cookie: member.cookie})).status, 201);
  const over = await f.api('/api/nuvora/upload/create', {method: 'POST', body: {filename: 'over.bin', totalBytes: 60}, cookie: member.cookie});
  assert.equal(over.status, 413);
  assert.equal(over.data.code, 'QUOTA_EXCEEDED');
  const storage = await f.api('/api/nuvora/storage', {cookie: member.cookie});
  assert.equal(storage.data.usedBytes, 50);
  assert.equal(storage.data.byUser.length, 1);
});

test('trash, restore and permanent delete', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const {fileId} = await f.uploadFile(cookie, {filename: 'apagar.jpg'});
  const before = await f.api('/api/nuvora/files', {cookie});
  assert.ok(before.data.files.some(x => x.id === fileId));
  const direct = await f.api(`/api/nuvora/files/${fileId}`, {method: 'DELETE', cookie});
  assert.equal(direct.status, 409);
  assert.equal(direct.data.code, 'NOT_IN_TRASH');
  const trash = await f.api(`/api/nuvora/files/${fileId}/trash`, {method: 'POST', cookie});
  assert.equal(trash.status, 200);
  const afterTrash = await f.api('/api/nuvora/files', {cookie});
  assert.ok(!afterTrash.data.files.some(x => x.id === fileId));
  const trashed = await f.api('/api/nuvora/trash', {cookie});
  assert.ok(trashed.data.files.some(x => x.id === fileId && x.trashedAt));
  assert.equal((await f.api(`/api/nuvora/files/${fileId}/trash`, {method: 'POST', cookie})).status, 409);
  const restore = await f.api(`/api/nuvora/files/${fileId}/restore`, {method: 'POST', cookie});
  assert.equal(restore.status, 200);
  assert.ok((await f.api('/api/nuvora/files', {cookie})).data.files.some(x => x.id === fileId));
  await f.api(`/api/nuvora/files/${fileId}/trash`, {method: 'POST', cookie});
  const gone = await f.api(`/api/nuvora/files/${fileId}`, {method: 'DELETE', cookie});
  assert.equal(gone.status, 200);
  assert.equal((await f.api(`/api/nuvora/files/${fileId}`, {cookie})).status, 404);
  assert.ok(!(await f.api('/api/nuvora/trash', {cookie})).data.files.some(x => x.id === fileId));
});

test('invite lifecycle: create, accept once, delete revokes', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const invite = await f.api('/api/nuvora/invites', {method: 'POST', body: {email: 'novo@nuvora.local', quotaBytes: 1024}, cookie: admin.cookie});
  assert.equal(invite.status, 201);
  assert.match(invite.data.link, /token=[0-9a-f]{64}/);
  const token = new URL(invite.data.link, f.base).searchParams.get('token');
  const accept = await f.api(`/api/nuvora/invites/${invite.data.id}/accept`, {method: 'POST', body: {token, name: 'Novo', password: 'member-password-123'}});
  assert.equal(accept.status, 201);
  assert.equal(accept.data.user.email, 'novo@nuvora.local');
  const again = await f.api(`/api/nuvora/invites/${invite.data.id}/accept`, {method: 'POST', body: {token, name: 'Novo', password: 'member-password-123'}});
  assert.equal(again.status, 400);
  assert.equal(again.data.code, 'INVALID_INVITE');
  const list = await f.api('/api/nuvora/invites', {cookie: admin.cookie});
  assert.equal(list.data.invites[0].usedAt !== null, true);
  assert.equal(list.data.invites[0].email, 'novo@nuvora.local');
  const invite2 = await f.api('/api/nuvora/invites', {method: 'POST', body: {email: 'outro@nuvora.local'}, cookie: admin.cookie});
  const deleted = await f.api(`/api/nuvora/invites/${invite2.data.id}`, {method: 'DELETE', cookie: admin.cookie});
  assert.equal(deleted.status, 200);
  const token2 = new URL(invite2.data.link, f.base).searchParams.get('token');
  const afterDelete = await f.api(`/api/nuvora/invites/${invite2.data.id}/accept`, {method: 'POST', body: {token: token2, name: 'Outro', password: 'member-password-123'}});
  assert.equal(afterDelete.status, 400);
  assert.equal(afterDelete.data.code, 'INVALID_INVITE');
  const member = await f.inviteMember(admin.cookie);
  assert.equal((await f.api('/api/nuvora/invites', {cookie: member.cookie})).status, 403);
});

test('admin users: self-demote is refused, delete moves files to the admin trash', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  const {fileId} = await f.uploadFile(member.cookie, {filename: 'do-membro.jpg'});
  const users = await f.api('/api/nuvora/users', {cookie: admin.cookie});
  assert.equal(users.status, 200);
  assert.equal(users.data.users.length, 2);
  assert.equal((await f.api('/api/nuvora/users', {cookie: member.cookie})).status, 403);
  const selfDemote = await f.api(`/api/nuvora/users/${admin.adminId}`, {method: 'PATCH', body: {role: 'member'}, cookie: admin.cookie});
  assert.equal(selfDemote.status, 409);
  assert.equal(selfDemote.data.code, 'SELF_OPERATION');
  const selfDisable = await f.api(`/api/nuvora/users/${admin.adminId}`, {method: 'PATCH', body: {disabled: true}, cookie: admin.cookie});
  assert.equal(selfDisable.status, 409);
  const patch = await f.api(`/api/nuvora/users/${member.memberId}`, {method: 'PATCH', body: {quotaBytes: 2048}, cookie: admin.cookie});
  assert.equal(patch.status, 200);
  assert.equal(patch.data.user.quotaBytes, 2048);
  const removed = await f.api(`/api/nuvora/users/${member.memberId}`, {method: 'DELETE', cookie: admin.cookie});
  assert.equal(removed.status, 200);
  assert.equal((await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'member@nuvora.local', password: 'member-password-123'}})).status, 401);
  const trash = await f.api('/api/nuvora/trash', {cookie: admin.cookie});
  assert.ok(trash.data.files.some(x => x.id === fileId && x.name === 'do-membro.jpg'));
});

test('sessions: admin lists and revokes, the revoked session stops working', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  const second = await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'member@nuvora.local', password: 'member-password-123'}});
  const secondCookie = f.sessionCookie(second);
  assert.notEqual(secondCookie, member.cookie);
  const sessions = await f.api('/api/nuvora/sessions', {cookie: admin.cookie});
  assert.equal(sessions.status, 200);
  const memberSessions = sessions.data.sessions.filter(s => s.userId === member.memberId);
  assert.equal(memberSessions.length, 2);
  assert.equal(memberSessions[0].userEmail, 'member@nuvora.local');
  assert.equal((await f.api('/api/nuvora/sessions', {cookie: member.cookie})).status, 403);
  const revoked = await f.api(`/api/nuvora/sessions/${memberSessions[0].id}`, {method: 'DELETE', cookie: admin.cookie});
  assert.equal(revoked.status, 200);
  // A sessão revogada não funciona mais; a outra continua (não importa qual das duas foi revogada).
  const firstMe = await f.api('/api/nuvora/me', {cookie: member.cookie});
  const secondMe = await f.api('/api/nuvora/me', {cookie: secondCookie});
  assert.equal([firstMe.status, secondMe.status].sort().join(','), '200,401');
  const logoutAll = await f.api('/api/nuvora/logout-all', {method: 'POST', cookie: firstMe.status === 200 ? member.cookie : secondCookie});
  assert.equal(logoutAll.status, 200);
  assert.equal((await f.api('/api/nuvora/me', {cookie: member.cookie})).status, 401);
  assert.equal((await f.api('/api/nuvora/me', {cookie: secondCookie})).status, 401);
});

test('albums: create, add, share, unshare', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  const {fileId} = await f.uploadFile(admin.cookie);
  const album = await f.api('/api/nuvora/albums', {method: 'POST', body: {name: 'Férias'}, cookie: admin.cookie});
  assert.equal(album.status, 201);
  const albumId = album.data.id;
  assert.equal((await f.api(`/api/nuvora/albums/${albumId}/files`, {method: 'POST', body: {fileId}, cookie: admin.cookie})).status, 200);
  assert.equal((await f.api(`/api/nuvora/albums/${albumId}/files`, {method: 'POST', body: {fileId}, cookie: admin.cookie})).status, 409);
  assert.equal((await f.api('/api/nuvora/albums', {cookie: member.cookie})).data.albums.length, 0);
  const share = await f.api(`/api/nuvora/albums/${albumId}/share`, {method: 'POST', body: {userId: member.memberId, permission: 'view'}, cookie: admin.cookie});
  assert.equal(share.status, 200);
  const shared = await f.api('/api/nuvora/albums', {cookie: member.cookie});
  assert.equal(shared.data.albums.length, 1);
  assert.equal(shared.data.albums[0].shared, true);
  const contents = await f.api(`/api/nuvora/albums/${albumId}`, {cookie: member.cookie});
  assert.equal(contents.data.files.length, 1);
  assert.equal(contents.data.files[0].id, fileId);
  assert.equal((await f.api(`/api/nuvora/albums/${albumId}/files`, {method: 'POST', body: {fileId}, cookie: member.cookie})).status, 403);
  const unshare = await f.api(`/api/nuvora/albums/${albumId}/share`, {method: 'DELETE', body: {userId: member.memberId}, cookie: admin.cookie});
  assert.equal(unshare.status, 200);
  assert.equal((await f.api('/api/nuvora/albums', {cookie: member.cookie})).data.albums.length, 0);
});

test('storage and audit are admin-scoped', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  await f.uploadFile(member.cookie, {filename: 'm.jpg', content: Buffer.from('12345')});
  const storage = await f.api('/api/nuvora/storage', {cookie: admin.cookie});
  assert.equal(storage.status, 200);
  assert.equal(storage.data.hdPresent, true);
  assert.equal(storage.data.hdLabel, 'Unidade USB');
  assert.equal(storage.data.totalBytes, 240 * 1024 ** 3);
  assert.equal(storage.data.usedBytes, 5);
  assert.equal(storage.data.byUser.length, 2);
  const memberStorage = await f.api('/api/nuvora/storage', {cookie: member.cookie});
  assert.equal(memberStorage.data.byUser.length, 1);
  assert.equal(memberStorage.data.byUser[0].usedBytes, 5);
  const audit = await f.api('/api/nuvora/audit', {cookie: admin.cookie});
  assert.equal(audit.status, 200);
  assert.ok(audit.data.events.some(e => e.action === 'login'));
  assert.ok(audit.data.events.some(e => e.action === 'setup_complete'));
  assert.equal((await f.api('/api/nuvora/audit', {cookie: member.cookie})).status, 403);
});

test('change-password revokes old sessions and issues a new one', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  const wrong = await f.api('/api/nuvora/change-password', {method: 'POST', body: {currentPassword: 'nope', password: 'new-member-pass-1', confirmPassword: 'new-member-pass-1'}, cookie: member.cookie});
  assert.equal(wrong.status, 400);
  assert.equal(wrong.data.code, 'INVALID_CURRENT_PASSWORD');
  const changed = await f.api('/api/nuvora/change-password', {method: 'POST', body: {currentPassword: 'member-password-123', password: 'new-member-pass-1', confirmPassword: 'new-member-pass-1'}, cookie: member.cookie});
  assert.equal(changed.status, 200);
  assert.ok(f.sessionCookie(changed));
  assert.equal((await f.api('/api/nuvora/me', {cookie: member.cookie})).status, 401);
  assert.equal((await f.api('/api/nuvora/me', {cookie: f.sessionCookie(changed)})).status, 200);
  assert.equal((await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'member@nuvora.local', password: 'member-password-123'}})).status, 401);
  assert.equal((await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'member@nuvora.local', password: 'new-member-pass-1'}})).status, 200);
  void admin;
});

test('upload create fails with 507 when the drive is missing', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  f.server.nuvora.state.hdPresent = false;
  const create = await f.api('/api/nuvora/upload/create', {method: 'POST', body: {filename: 'x.bin', totalBytes: 10}, cookie});
  assert.equal(create.status, 507);
  assert.equal(create.data.code, 'HD_MISSING');
  const storage = await f.api('/api/nuvora/storage', {cookie});
  assert.equal(storage.data.hdPresent, false);
  f.server.nuvora.state.hdPresent = true;
  assert.equal((await f.api('/api/nuvora/upload/create', {method: 'POST', body: {filename: 'x.bin', totalBytes: 10}, cookie})).status, 201);
});

test('complete reports a duplicate and rejects a checksum mismatch', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const content = Buffer.from('same-content');
  const first = await f.uploadFile(cookie, {filename: 'um.jpg', content});
  assert.equal(first.complete.duplicateOf, undefined);
  const second = await f.uploadFile(cookie, {filename: 'dois.jpg', content});
  assert.equal(second.complete.duplicateOf, first.fileId);
  const create = await f.api('/api/nuvora/upload/create', {method: 'POST', body: {filename: 'bad.bin', totalBytes: 5, sha256: sha256('expected')}, cookie});
  const uploadId = create.data.uploadId;
  const patch = await fetch(`${f.base}/api/nuvora/upload/${uploadId}`, {method: 'PATCH', headers: {'X-Homedroid-Request': '1', Cookie: cookie, 'Upload-Offset': '0', 'Content-Type': 'application/offset+octet-stream'}, body: Buffer.from('other')});
  assert.equal(patch.status, 204);
  const complete = await f.api(`/api/nuvora/upload/${uploadId}/complete`, {method: 'POST', cookie});
  assert.equal(complete.status, 422);
  assert.equal(complete.data.code, 'CHECKSUM_MISMATCH');
});

test('favorites filter the file list', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  const a = await f.uploadFile(cookie, {filename: 'a.jpg'});
  await f.uploadFile(cookie, {filename: 'b.jpg'});
  const fav = await f.api(`/api/nuvora/files/${a.fileId}/favorite`, {method: 'POST', body: {favorite: true}, cookie});
  assert.equal(fav.status, 200);
  const onlyFav = await f.api('/api/nuvora/files?favorites=1', {cookie});
  assert.deepEqual(onlyFav.data.files.map(x => x.name), ['a.jpg']);
  assert.equal(onlyFav.data.files[0].favorite, true);
  const unfav = await f.api(`/api/nuvora/files/${a.fileId}/favorite`, {method: 'POST', body: {favorite: false}, cookie});
  assert.equal(unfav.status, 200);
  assert.deepEqual((await f.api('/api/nuvora/files?favorites=1', {cookie})).data.files, []);
});

test('mkdir validates names and rejects duplicates at the root', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  assert.equal((await f.api('/api/nuvora/files/mkdir', {method: 'POST', body: {name: 'Fotos'}, cookie})).status, 201);
  const dup = await f.api('/api/nuvora/files/mkdir', {method: 'POST', body: {name: 'Fotos'}, cookie});
  assert.equal(dup.status, 409);
  assert.equal(dup.data.code, 'ALREADY_EXISTS');
  assert.equal((await f.api('/api/nuvora/files/mkdir', {method: 'POST', body: {name: '../fora'}, cookie})).status, 400);
  assert.equal((await f.api('/api/nuvora/files/mkdir', {method: 'POST', body: {name: ''}, cookie})).status, 400);
  const root = await f.api('/api/nuvora/files', {cookie});
  assert.deepEqual(root.data.files.map(x => x.name), ['Fotos']);
  assert.equal(root.data.parent, null);
});

test('remote access: GET shows the Tailscale state, só para administradores', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  assert.equal((await f.api('/api/nuvora/remote-access')).status, 401);
  assert.equal((await f.api('/api/nuvora/remote-access', {cookie: member.cookie})).status, 403);
  // Módulo desligado: sem URL pública e state Stopped.
  const off = await f.api('/api/nuvora/remote-access', {cookie: admin.cookie});
  assert.equal(off.status, 200);
  assert.deepEqual(off.data, {
    tailscaleEnabled: false, serve: 'off', hostname: 'homedroid', publicUrl: null,
    state: 'Stopped', authUrl: null, loginRequired: false,
  });
  // Ligado, funnel e Running: a URL pública é o endereço do tailnet.
  Object.assign(f.server.nuvora.state.tailscale, {
    enabled: true, serve: 'funnel', hostname: 'homedroid', state: 'Running',
    authUrl: '', dnsName: 'homedroid.tail1234.ts.net',
  });
  const on = await f.api('/api/nuvora/remote-access', {cookie: admin.cookie});
  assert.equal(on.status, 200);
  assert.equal(on.data.tailscaleEnabled, true);
  assert.equal(on.data.serve, 'funnel');
  assert.equal(on.data.publicUrl, 'https://homedroid.tail1234.ts.net');
  assert.equal(on.data.state, 'Running');
  assert.equal(on.data.loginRequired, false);
  // Tailnet (não funnel) não tem URL pública, mesmo Running.
  f.server.nuvora.state.tailscale.serve = 'tailnet';
  const tailnet = await f.api('/api/nuvora/remote-access', {cookie: admin.cookie});
  assert.equal(tailnet.data.publicUrl, null);
  assert.equal(tailnet.data.serve, 'tailnet');
  // Aguardando login: o link de login volta e loginRequired é true.
  Object.assign(f.server.nuvora.state.tailscale, {
    serve: 'off', state: 'NeedsLogin', authUrl: 'https://login.tailscale.com/a/1a2b3c', dnsName: '',
  });
  const login = await f.api('/api/nuvora/remote-access', {cookie: admin.cookie});
  assert.equal(login.data.authUrl, 'https://login.tailscale.com/a/1a2b3c');
  assert.equal(login.data.loginRequired, true);
  assert.equal(login.data.publicUrl, null);
});

test('remote access: POST validates serve, requires Tailscale on, and saves the mode', async t => {
  const f = await fixture(t);
  const admin = await f.setupAdmin();
  const member = await f.inviteMember(admin.cookie);
  assert.equal((await f.api('/api/nuvora/remote-access', {method: 'POST', body: {serve: 'funnel'}})).status, 401);
  assert.equal((await f.api('/api/nuvora/remote-access', {method: 'POST', body: {serve: 'funnel'}, cookie: member.cookie})).status, 403);
  // Modo inválido é 400 mesmo com o módulo desligado (a validação vem antes).
  const bad = await f.api('/api/nuvora/remote-access', {method: 'POST', body: {serve: 'publico'}, cookie: admin.cookie});
  assert.equal(bad.status, 400);
  assert.equal(bad.data.code, 'INVALID_SERVE');
  assert.equal((await f.api('/api/nuvora/remote-access', {method: 'POST', body: {}, cookie: admin.cookie})).status, 400);
  // Modo válido com o módulo desligado é 409.
  const disabled = await f.api('/api/nuvora/remote-access', {method: 'POST', body: {serve: 'funnel'}, cookie: admin.cookie});
  assert.equal(disabled.status, 409);
  assert.equal(disabled.data.code, 'TAILSCALE_DISABLED');
  // Ligado: salva o modo e devolve o formato do GET.
  Object.assign(f.server.nuvora.state.tailscale, {
    enabled: true, serve: 'off', hostname: 'homedroid', state: 'Running',
    authUrl: '', dnsName: 'homedroid.tail1234.ts.net',
  });
  const saved = await f.api('/api/nuvora/remote-access', {method: 'POST', body: {serve: 'funnel'}, cookie: admin.cookie});
  assert.equal(saved.status, 200);
  assert.equal(saved.data.serve, 'funnel');
  assert.equal(saved.data.tailscaleEnabled, true);
  assert.equal(saved.data.publicUrl, 'https://homedroid.tail1234.ts.net');
  assert.equal(saved.data.hostname, 'homedroid');
  const after = await f.api('/api/nuvora/remote-access', {cookie: admin.cookie});
  assert.equal(after.data.serve, 'funnel');
  const backOff = await f.api('/api/nuvora/remote-access', {method: 'POST', body: {serve: 'off'}, cookie: admin.cookie});
  assert.equal(backOff.status, 200);
  assert.equal(backOff.data.serve, 'off');
  assert.equal(backOff.data.publicUrl, null);
});

test('remote access POST shares the login rate limit', async t => {
  const f = await fixture(t);
  const {cookie} = await f.setupAdmin();
  Object.assign(f.server.nuvora.state.tailscale, {enabled: true, state: 'Running', dnsName: 'homedroid.tail1234.ts.net'});
  for (let i = 0; i < 5; i++) {
    const attempt = await f.api('/api/nuvora/login', {method: 'POST', body: {email: 'admin@nuvora.local', password: 'wrong-password'}});
    assert.equal(attempt.status, 401, `attempt ${i + 1}`);
  }
  const limited = await f.api('/api/nuvora/remote-access', {method: 'POST', body: {serve: 'tailnet'}, cookie});
  assert.equal(limited.status, 429);
  assert.equal(limited.data.code, 'RATE_LIMITED');
  assert.equal(typeof limited.data.retryAfter, 'number');
  assert.ok(limited.data.retryAfter > 0);
});
