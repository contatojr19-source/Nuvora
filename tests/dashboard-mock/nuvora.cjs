#!/usr/bin/env node
'use strict';
// Mock Node das rotas /api/nuvora/* (Fase 2, M3): espelha o NuvoraApi.kt com
// estado em memória — usuários, sessões, arquivos (com conteúdo), uploads
// TUS, álbuns, lixeira e auditoria. Não toca em disco nem executa nada.
// O server.cjs delega para cá antes do gate de auth do dashboard, como o
// Dashboard.kt desvia para o NuvoraApi antes do authorized(r).
const crypto = require('node:crypto');

const sha256Hex = s => crypto.createHash('sha256').update(s).digest('hex');
// Senha "hasheada" só para o mock: nunca é o PBKDF2 do Nuvora real.
const hashPassword = pw => sha256Hex(`nuvora-mock:${pw}`);
const newId = () => crypto.randomUUID();
const newToken = () => crypto.randomBytes(32).toString('hex');
const now = () => Date.now();
const SESSION_MS = 30 * 24 * 3600 * 1000;
const INVITE_MS = 7 * 24 * 3600 * 1000;
const UPLOAD_TTL_MS = 7 * 24 * 3600 * 1000;
const DEFAULT_MEMBER_QUOTA = 50 * 1024 ** 3;
const MAX_PAGE = 200;
const EMAIL_RE = /^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$/;
const SHA256_RE = /^[0-9a-f]{64}$/;

/** CSRF: o mesmo que AuthSecurity.browserAllowed — GET/HEAD passam, o resto exige o header ou Bearer. */
function browserAllowed(req, method) {
  if (req.headers['sec-fetch-site'] === 'cross-site') return false;
  if (req.headers.origin) {
    const authority = /^https?:\/\/([^/?#@]+)$/.exec(req.headers.origin)?.[1];
    if (authority?.toLowerCase() !== req.headers.host?.toLowerCase()) return false;
  }
  return method === 'GET' || method === 'HEAD' ||
    req.headers['x-homedroid-request'] === '1' ||
    /^Bearer \S{1,128}$/i.test(req.headers.authorization || '');
}

function createNuvora({send, fail, need}) {
  const state = {
    setupDone: false,
    serverName: 'Mock TV Box',
    version: '1.2.0',
    model: 'MXQ 5G',
    abi: 'arm64-v8a',
    ramMb: 2048,
    volumes: [{uuid: '1234-ABCD', label: 'Unidade USB', freeBytes: 200 * 1024 ** 3, totalBytes: 240 * 1024 ** 3, writable: true, filesystem: 'exfat'}],
    issues: [],
    hdPresent: true,
    users: [],
    invites: [],
    sessions: [],
    files: [],
    albums: [],
    shares: [],
    uploads: [],
    audit: [],
    pairings: [],
    // Tailscale (acesso remoto): espelha Config.tailscale* + Tailscale.status().
    tailscale: {enabled: false, serve: 'off', hostname: 'homedroid', state: 'Stopped', authUrl: '', dnsName: ''},
    meta: new Map(),
    failedAttempts: 0,
    blockedUntil: 0,
  };
  // Erro da API com código estável: o server.cjs devolve {error, code}.
  const apiFail = (status, message, slug) => { throw Object.assign(new Error(message), {code: status, slug}); };
  const notFound = (what = 'Não encontrado') => apiFail(404, what, 'NOT_FOUND');
  const userPublic = u => ({id: u.id, name: u.name, email: u.email, role: u.role, quotaBytes: u.quotaBytes, usedBytes: u.usedBytes, disabled: u.disabled, createdAt: u.createdAt, updatedAt: u.updatedAt});
  const audit = (userId, action, targetType, targetId, detail, ip) => {
    state.audit.push({id: state.audit.length + 1, userId, action, targetType, targetId, detail, ip, createdAt: now()});
  };
  const userById = id => state.users.find(u => u.id === id);
  const fileById = id => state.files.find(f => f.id === id);
  const uploadById = id => state.uploads.find(u => u.id === id);
  const albumById = id => state.albums.find(a => a.id === id);
  const hdRoot = () => state.hdPresent ? {totalSpace: state.volumes[0].totalBytes, usableSpace: state.volumes[0].freeBytes} : null;
  const requireHd = () => hdRoot() || apiFail(507, 'A unidade de armazenamento não está conectada', 'HD_MISSING');
  const userRootPrefix = uid => `users/${uid}`;
  const duplicateName = (ownerId, parentId, name) => state.files.some(f =>
    f.ownerId === ownerId && (f.parentId || null) === (parentId || null) && f.name === name);
  const validateName = name => {
    if (!name || !name.trim() || name.length > 255 || name === '.' || name === '..' || name.includes('/') || /[\x00-\x1f\x7f]/.test(name)) return 'Nome inválido';
    return null;
  };
  const sessionCookie = token => `nuvora_session=${token}; Path=/api/nuvora; HttpOnly; SameSite=Strict`;
  const clearCookie = () => 'nuvora_session=; Max-Age=0; Path=/api/nuvora; HttpOnly; SameSite=Strict';
  function newSession(userId, req) {
    const token = newToken();
    state.sessions.push({id: newId(), userId, token, tokenHash: sha256Hex(token), createdAt: now(), expiresAt: now() + SESSION_MS, lastSeenAt: now(), ip: '127.0.0.1', userAgent: req.headers['user-agent'] || null, revoked: false});
    return token;
  }
  function sessionUser(req) {
    const cookie = /(?:^|;\s*)nuvora_session=([^;]+)/.exec(req.headers.cookie || '')?.[1];
    const bearer = /^Bearer (\S+)$/i.exec(req.headers.authorization || '')?.[1];
    const token = cookie || bearer;
    if (!token) return null;
    const session = state.sessions.find(s => s.tokenHash === sha256Hex(token) && !s.revoked && s.expiresAt > now());
    if (!session) return null;
    const user = userById(session.userId);
    if (!user || user.disabled) return null;
    session.lastSeenAt = now();
    session.expiresAt = now() + SESSION_MS;
    return user;
  }
  const requireSession = req => sessionUser(req) || apiFail(401, 'faça login primeiro', 'UNAUTHORIZED');
  const requireAdmin = user => user.role === 'admin' ? user : apiFail(403, 'só para administradores', 'FORBIDDEN');
  // Rate limiting (uma instância, como o AuthSecurity do NuvoraApi): 5 falhas -> 15 min.
  function rateLimited(res) {
    if (now() < state.blockedUntil) {
      const retryAfter = Math.ceil((state.blockedUntil - now()) / 1000);
      send(res, {error: `Tentativas demais. Tente de novo em ${retryAfter} segundos.`, code: 'RATE_LIMITED', retryAfter}, 429, {'Retry-After': String(retryAfter)});
      return true;
    }
    return false;
  }
  const recordFailure = () => { if (++state.failedAttempts >= 5) state.blockedUntil = now() + 15 * 60 * 1000; };
  const recordSuccess = () => { state.failedAttempts = 0; state.blockedUntil = 0; };
  // Permissão efetiva: dono, compartilhamento direto ou herdado de pasta ancestral.
  function effectivePermission(file, user) {
    if (file.ownerId === user.id) return 'owner';
    let current = file;
    while (current) {
      const share = state.shares.find(s => s.fileId === current.id && s.sharedWith === user.id);
      if (share) return share.permission;
      current = current.parentId ? fileById(current.parentId) : null;
    }
    return null;
  }
  const requireReadable = (user, id, download) => {
    const file = fileById(id) || notFound('Arquivo não encontrado');
    if (file.trashedAt != null) notFound('Arquivo não encontrado');
    const permission = effectivePermission(file, user) || notFound('Arquivo não encontrado');
    if (download && permission !== 'owner' && permission !== 'download') apiFail(403, 'Este arquivo é compartilhado só para visualização', 'FORBIDDEN');
    return file;
  };
  const requireOwner = (user, id) => {
    const file = fileById(id) || notFound('Arquivo não encontrado');
    const permission = effectivePermission(file, user) || notFound('Arquivo não encontrado');
    if (permission !== 'owner') apiFail(403, 'Só o dono pode fazer isto', 'FORBIDDEN');
    return file;
  };
  const fileJson = (file, user) => ({
    id: file.id, name: file.name, kind: file.kind, sizeBytes: file.sizeBytes,
    mime: file.mime || null, sha256: file.sha256 || null, modified: file.updatedAt,
    createdAt: file.createdAt, trashedAt: file.trashedAt ?? null,
    shared: file.ownerId !== user.id || state.shares.some(s => s.fileId === file.id),
    favorite: state.meta.has(`favorite:${user.id}:${file.id}`),
  });
  const albumJson = (album, user) => ({
    id: album.id, name: album.name, ownerId: album.ownerId, coverFileId: album.coverFileId || null,
    shared: album.ownerId !== user.id, createdAt: album.createdAt, updatedAt: album.updatedAt,
  });
  const resolveParentFolder = (parentId, uid) => {
    const parent = fileById(parentId) || notFound('Pasta pai não encontrada');
    if (parent.kind !== 'folder') apiFail(400, 'O pai não é uma pasta', 'INVALID_REQUEST');
    if (parent.ownerId !== uid) apiFail(403, 'A pasta pai não é sua', 'FORBIDDEN');
    if (parent.trashedAt != null) apiFail(409, 'A pasta pai está na lixeira', 'CONFLICT');
    return parent;
  };
  const ancestorsOf = id => {
    const out = [];
    let current = fileById(id);
    while (current?.parentId) { out.push(current.parentId); current = fileById(current.parentId); }
    return out;
  };
  function sendFile(req, res, url, name, data, type) {
    const headers = {'Content-Type': type, 'Accept-Ranges': 'bytes', 'Content-Disposition': `${url.searchParams.has('inline') ? 'inline' : 'attachment'}; filename*=UTF-8''${encodeURIComponent(name)}`};
    const range = /^bytes=(\d*)-(\d*)$/.exec(req.headers.range || '');
    if (range) {
      const start = range[1] ? +range[1] : Math.max(0, data.length - +range[2]);
      const end = range[1] && range[2] ? Math.min(+range[2], data.length - 1) : data.length - 1;
      if (start > end || start >= data.length) return send(res, Buffer.alloc(0), 416, {'Content-Range': `bytes */${data.length}`});
      return send(res, data.subarray(start, end + 1), 206, {...headers, 'Content-Range': `bytes ${start}-${end}/${data.length}`});
    }
    send(res, data, 200, headers);
  }
  const page = (limit, offset) => ({limit: Math.min(Math.max(limit || 50, 1), MAX_PAGE), offset: Math.max(offset || 0, 0)});

  async function handle(req, res, url, method, body, raw) {
    if (!browserAllowed(req, method)) apiFail(403, 'Use o Nuvora pelo endereço dele mesmo', 'FORBIDDEN');
    const seg = url.pathname.slice('/api/nuvora/'.length).split('/').filter(Boolean).map(decodeURIComponent);
    const q = url.searchParams;
    const ok = {ok: true};
    // --- status e setup ---------------------------------------------------------------
    if (method === 'GET' && seg.join('/') === 'status') {
      const base = {setupDone: state.setupDone, serverName: state.serverName, version: state.version};
      if (state.setupDone) return send(res, {...base, volumes: [], issues: []});
      return send(res, {...base, model: state.model, abi: state.abi, ramMb: state.ramMb, volumes: state.volumes, issues: state.issues});
    }
    if (method === 'POST' && seg.join('/') === 'setup') {
      if (state.setupDone) apiFail(409, 'A configuração já foi feita', 'SETUP_DONE');
      if (rateLimited(res)) return;
      const {name, email, password, confirmPassword, hdRoot: hdUuid} = body;
      if (password !== confirmPassword) { recordFailure(); apiFail(400, 'As senhas não conferem', 'PASSWORD_MISMATCH'); }
      const bad = !name?.trim() || name.trim().length > 64 ? 'Digite um nome'
        : !EMAIL_RE.test(String(email || '').trim().toLowerCase()) ? 'Digite um endereço de e-mail válido'
        : typeof password !== 'string' || password.length < 12 ? 'Use uma senha de pelo menos 12 caracteres'
        : password.length > 128 ? 'A senha deve ter no máximo 128 caracteres'
        : !state.volumes.some(v => v.uuid === String(hdUuid || '').trim()) ? 'A unidade selecionada não foi encontrada'
        : null;
      if (bad) { recordFailure(); apiFail(400, bad, 'INVALID_REQUEST'); }
      if (state.users.some(u => u.email === String(email).trim().toLowerCase())) { recordFailure(); apiFail(400, 'Já existe uma conta com este e-mail', 'INVALID_REQUEST'); }
      const user = {id: newId(), email: String(email).trim().toLowerCase(), name: name.trim(), role: 'admin', passwordHash: hashPassword(password), quotaBytes: 0, usedBytes: 0, disabled: false, createdAt: now(), updatedAt: now()};
      state.users.push(user);
      state.setupDone = true;
      audit(user.id, 'setup_complete', 'user', user.id, null, '127.0.0.1');
      recordSuccess();
      return send(res, {ok: true, userId: user.id}, 201);
    }
    // --- sessão -------------------------------------------------------------------------
    if (method === 'POST' && seg.join('/') === 'login') {
      if (rateLimited(res)) return;
      const email = String(body.email || '').trim().toLowerCase();
      const user = state.users.find(u => u.email === email);
      const valid = user && !user.disabled && user.passwordHash === hashPassword(String(body.password || ''));
      if (!valid) {
        recordFailure();
        audit(user?.id || null, 'login_failed', 'user', user?.id || null, null, '127.0.0.1');
        apiFail(401, 'E-mail ou senha inválidos', 'INVALID_CREDENTIALS');
      }
      recordSuccess();
      const token = newSession(user.id, req);
      audit(user.id, 'login', 'user', user.id, null, '127.0.0.1');
      return send(res, {ok: true, user: userPublic(user)}, 200, {'Set-Cookie': sessionCookie(token)});
    }
    if (method === 'POST' && seg.join('/') === 'logout') {
      const token = /(?:^|;\s*)nuvora_session=([^;]+)/.exec(req.headers.cookie || '')?.[1] ||
        /^Bearer (\S+)$/i.exec(req.headers.authorization || '')?.[1];
      if (token) {
        const session = state.sessions.find(s => s.tokenHash === sha256Hex(token));
        if (session) session.revoked = true;
      }
      return send(res, ok, 200, {'Set-Cookie': clearCookie()});
    }
    if (method === 'POST' && seg.join('/') === 'logout-all') {
      const user = requireSession(req);
      for (const s of state.sessions.filter(s => s.userId === user.id)) s.revoked = true;
      return send(res, ok, 200, {'Set-Cookie': clearCookie()});
    }
    if (method === 'GET' && seg.join('/') === 'me') return send(res, userPublic(requireSession(req)));
    if (method === 'POST' && seg.join('/') === 'change-password') {
      const user = requireSession(req);
      const {currentPassword, password, confirmPassword} = body;
      if (password !== confirmPassword) apiFail(400, 'As senhas não conferem', 'PASSWORD_MISMATCH');
      if (!user || user.passwordHash !== hashPassword(String(currentPassword || ''))) apiFail(400, 'A senha atual está incorreta', 'INVALID_CURRENT_PASSWORD');
      const min = user.role === 'admin' ? 12 : 8;
      if (typeof password !== 'string' || password.length < min || password.length > 128) apiFail(400, 'Invalid password', 'INVALID_REQUEST');
      user.passwordHash = hashPassword(password);
      user.updatedAt = now();
      for (const s of state.sessions.filter(s => s.userId === user.id)) s.revoked = true;
      const token = newSession(user.id, req);
      return send(res, {ok: true, user: userPublic(user)}, 200, {'Set-Cookie': sessionCookie(token)});
    }
    // --- usuários e convites --------------------------------------------------------------
    if (method === 'GET' && seg.join('/') === 'users') {
      requireAdmin(requireSession(req));
      return send(res, {users: state.users.map(userPublic)});
    }
    if (method === 'PATCH' && seg.length === 2 && seg[0] === 'users') {
      const requester = requireAdmin(requireSession(req));
      const target = userById(seg[1]) || notFound('Usuário não encontrado');
      if (seg[1] === requester.id && (body.role === 'member' || body.disabled === true)) apiFail(409, 'Você não pode rebaixar nem desativar a própria conta', 'SELF_OPERATION');
      if (body.name !== undefined) {
        if (!String(body.name).trim() || String(body.name).trim().length > 64) apiFail(400, 'Nome inválido', 'INVALID_REQUEST');
        target.name = String(body.name).trim();
      }
      if (body.quotaBytes !== undefined) {
        if (!Number.isInteger(body.quotaBytes) || body.quotaBytes < 0) apiFail(400, 'quotaBytes deve ser zero ou maior', 'INVALID_REQUEST');
        target.quotaBytes = body.quotaBytes;
      }
      if (body.role !== undefined) {
        if (!['admin', 'member'].includes(body.role)) apiFail(400, 'Função inválida', 'INVALID_REQUEST');
        if (target.role === 'admin' && body.role === 'member' && state.users.filter(u => u.role === 'admin').length <= 1) apiFail(409, 'Não é possível rebaixar o último administrador', 'LAST_ADMIN');
        target.role = body.role;
      }
      if (body.disabled !== undefined) {
        if (target.role === 'admin' && body.disabled === true && state.users.filter(u => u.role === 'admin').length <= 1) apiFail(409, 'Não é possível desativar o último administrador', 'LAST_ADMIN');
        target.disabled = !!body.disabled;
      }
      target.updatedAt = now();
      return send(res, {ok: true, user: userPublic(target)});
    }
    if (method === 'DELETE' && seg.length === 2 && seg[0] === 'users') {
      const requester = requireAdmin(requireSession(req));
      const target = userById(seg[1]) || notFound('Usuário não encontrado');
      if (target.role === 'admin' && state.users.filter(u => u.role === 'admin').length <= 1) apiFail(409, 'Não é possível apagar o último administrador', 'LAST_ADMIN');
      const taken = new Set(state.files.filter(f => f.ownerId === requester.id && !f.parentId).map(f => f.name));
      for (const file of state.files.filter(f => f.ownerId === target.id)) {
        let name = file.name;
        if (taken.has(name)) { let n = 2; while (taken.has(`${name} (${n})`)) n++; name = `${name} (${n})`; }
        taken.add(name);
        Object.assign(file, {ownerId: requester.id, parentId: null, name, trashedAt: now()});
      }
      for (const album of state.albums.filter(a => a.ownerId === target.id)) album.ownerId = requester.id;
      for (const upload of state.uploads.filter(u => u.ownerId === target.id)) { if (upload.status === 'active') upload.status = 'aborted'; upload.ownerId = requester.id; }
      state.users = state.users.filter(u => u !== target);
      state.sessions = state.sessions.filter(s => s.userId !== target.id);
      return send(res, ok);
    }
    if (method === 'POST' && seg.join('/') === 'invites') {
      const admin = requireAdmin(requireSession(req));
      const email = String(body.email || '').trim().toLowerCase();
      const role = body.role || 'member';
      const quotaBytes = body.quotaBytes !== undefined ? body.quotaBytes : role === 'admin' ? 0 : DEFAULT_MEMBER_QUOTA;
      if (!EMAIL_RE.test(email)) apiFail(400, 'E-mail inválido', 'INVALID_REQUEST');
      if (!['admin', 'member'].includes(role)) apiFail(400, 'Função inválida', 'INVALID_REQUEST');
      if (!Number.isInteger(quotaBytes) || quotaBytes < 0) apiFail(400, 'quotaBytes deve ser zero ou maior', 'INVALID_REQUEST');
      if (state.users.some(u => u.email === email)) apiFail(409, 'E-mail já cadastrado', 'EMAIL_EXISTS');
      const token = newToken();
      const invite = {id: newId(), email, role, token, tokenHash: sha256Hex(token), expiresAt: now() + INVITE_MS, usedAt: null, createdBy: admin.id};
      state.invites.push(invite);
      state.meta.set(`invite_quota:${invite.id}`, String(quotaBytes));
      return send(res, {id: invite.id, email, role, quotaBytes, expiresAt: invite.expiresAt, link: `/nuvora/login?invite=${invite.id}&token=${token}`}, 201);
    }
    if (method === 'GET' && seg.join('/') === 'invites') {
      requireAdmin(requireSession(req));
      return send(res, {invites: state.invites.map(i => ({id: i.id, email: i.email, role: i.role, expiresAt: i.expiresAt, usedAt: i.usedAt, createdBy: i.createdBy}))});
    }
    if (method === 'DELETE' && seg.length === 2 && seg[0] === 'invites') {
      requireAdmin(requireSession(req));
      const at = state.invites.findIndex(i => i.id === seg[1]);
      if (at < 0) notFound('Convite não encontrado');
      state.invites.splice(at, 1);
      state.meta.delete(`invite_quota:${seg[1]}`);
      return send(res, ok);
    }
    if (method === 'POST' && seg.length === 3 && seg[0] === 'invites' && seg[2] === 'accept') {
      if (rateLimited(res)) return;
      const invite = state.invites.find(i => i.id === seg[1]);
      if (!invite || invite.tokenHash !== sha256Hex(String(body.token || ''))) { recordFailure(); apiFail(400, 'Convite inválido ou expirado', 'INVALID_INVITE'); }
      const bad = !String(body.name || '').trim() || String(body.name).trim().length > 64 ? 'Nome inválido'
        : typeof body.password !== 'string' || body.password.length < 8 || body.password.length > 128 ? 'Invalid password' : null;
      if (bad) { recordFailure(); apiFail(400, bad, 'INVALID_REQUEST'); }
      if (invite.usedAt != null || invite.expiresAt <= now()) { recordFailure(); apiFail(400, 'Convite inválido ou expirado', 'INVALID_INVITE'); }
      if (state.users.some(u => u.email === invite.email)) { recordFailure(); apiFail(409, 'E-mail já cadastrado', 'EMAIL_EXISTS'); }
      const quota = Number(state.meta.get(`invite_quota:${invite.id}`) || 0);
      const user = {id: newId(), email: invite.email, name: String(body.name).trim(), role: invite.role, passwordHash: hashPassword(body.password), quotaBytes: quota, usedBytes: 0, disabled: false, createdAt: now(), updatedAt: now()};
      state.users.push(user);
      invite.usedAt = now();
      state.meta.delete(`invite_quota:${invite.id}`);
      recordSuccess();
      const token = newSession(user.id, req);
      return send(res, {ok: true, userId: user.id, user: userPublic(user)}, 201, {'Set-Cookie': sessionCookie(token)});
    }
    // --- sessões, armazenamento e auditoria -------------------------------------------------
    if (method === 'GET' && seg.join('/') === 'sessions') {
      requireAdmin(requireSession(req));
      return send(res, {sessions: state.sessions.filter(s => !s.revoked && s.expiresAt > now()).map(s => {
        const owner = userById(s.userId);
        return {id: s.id, userId: s.userId, userEmail: owner?.email || null, userName: owner?.name || null, createdAt: s.createdAt, expiresAt: s.expiresAt, lastSeenAt: s.lastSeenAt, ip: s.ip, userAgent: s.userAgent};
      })});
    }
    if (method === 'DELETE' && seg.length === 2 && seg[0] === 'sessions') {
      const requester = requireSession(req);
      const session = state.sessions.find(s => s.id === seg[1]) || notFound('Sessão não encontrada');
      if (session.userId !== requester.id && requester.role !== 'admin') apiFail(403, 'Só o dono da sessão ou um administrador pode revogar esta sessão', 'FORBIDDEN');
      session.revoked = true;
      return send(res, ok);
    }
    if (method === 'GET' && seg.join('/') === 'storage') {
      const user = requireSession(req);
      const root = hdRoot();
      const users = user.role === 'admin' ? state.users : [user];
      return send(res, {
        totalBytes: root?.totalSpace || 0, freeBytes: root?.usableSpace || 0,
        usedBytes: users.reduce((n, u) => n + u.usedBytes, 0),
        byUser: users.map(u => ({userId: u.id, name: u.name, email: u.email, usedBytes: u.usedBytes, quotaBytes: u.quotaBytes})),
        hdPresent: root != null, hdLabel: root ? state.volumes[0].label : null,
      });
    }
    if (method === 'GET' && seg.join('/') === 'audit') {
      requireAdmin(requireSession(req));
      const limit = Math.min(Math.max(+q.get('limit') || 50, 1), MAX_PAGE);
      return send(res, {events: [...state.audit].reverse().slice(0, limit).map(e => ({id: e.id, userId: e.userId, action: e.action, targetType: e.targetType, targetId: e.targetId, detail: e.detail, ip: e.ip, createdAt: e.createdAt}))});
    }
    // --- pareamento por QR (Fase 3, opcional e extra) ------------------------------------
    // Só o SHA-256 do token fica guardado (pairing:<sha256> -> expiração em
    // epoch ms), como no NuvoraApi.kt; o token em claro volta uma vez no POST.
    if (method === 'POST' && seg.join('/') === 'pairing') {
      requireAdmin(requireSession(req));
      const token = newToken();
      const expiresAt = now() + 15 * 60 * 1000;
      state.pairings.push({tokenHash: sha256Hex(token), expiresAt});
      return send(res, {token, expiresAt, url: `http://${req.headers.host}`}, 201);
    }
    if (method === 'GET' && seg.length === 2 && seg[0] === 'pairing') {
      if (rateLimited(res)) return;
      const entry = state.pairings.find(p => p.tokenHash === sha256Hex(seg[1]));
      if (!entry || entry.expiresAt <= now()) {
        if (entry) state.pairings = state.pairings.filter(p => p !== entry);
        recordFailure();
        apiFail(400, 'Token de pareamento inválido ou expirado', 'INVALID_PAIRING');
      }
      state.pairings = state.pairings.filter(p => p !== entry);
      recordSuccess();
      return send(res, {ok: true, serverName: state.serverName, setupDone: state.setupDone});
    }
    // --- acesso remoto (Tailscale) ---------------------------------------------------------
    // Espelha o NuvoraRemoteAccessCore: publicUrl só existe com serve funnel e
    // o daemon Running; com o módulo desligado, state é Stopped e nada de URL.
    const remoteAccessJson = () => {
      const t = state.tailscale;
      const publicUrl = t.enabled && t.serve === 'funnel' && t.state === 'Running' && t.dnsName
        ? `https://${t.dnsName}` : null;
      return {
        tailscaleEnabled: t.enabled, serve: t.serve, hostname: t.hostname, publicUrl,
        state: t.enabled ? t.state : 'Stopped',
        authUrl: t.enabled && t.authUrl ? t.authUrl : null,
        loginRequired: !!(t.enabled && t.authUrl),
      };
    };
    if (method === 'GET' && seg.join('/') === 'remote-access') {
      requireAdmin(requireSession(req));
      return send(res, remoteAccessJson());
    }
    if (method === 'POST' && seg.join('/') === 'remote-access') {
      requireAdmin(requireSession(req));
      // Mesmo rate limit do login (instância única): um peer bloqueado por
      // falhas de login recebe 429 aqui também; o POST de um admin conta
      // como sucesso e zera o contador, como no login.
      if (rateLimited(res)) return;
      const serve = body.serve;
      if (!['off', 'tailnet', 'funnel'].includes(serve)) apiFail(400, 'Modo de publicação inválido', 'INVALID_SERVE');
      if (!state.tailscale.enabled) apiFail(409, 'Ligue o módulo Tailscale primeiro', 'TAILSCALE_DISABLED');
      state.tailscale.serve = serve;
      recordSuccess();
      return send(res, remoteAccessJson());
    }
    // --- lixeira -----------------------------------------------------------------------------
    if (method === 'GET' && seg.join('/') === 'trash') {
      const user = requireSession(req);
      const {limit, offset} = page(+q.get('limit'), +q.get('offset'));
      const rows = state.files.filter(f => f.trashedAt != null && (user.role === 'admin' || f.ownerId === user.id))
        .sort((a, b) => b.trashedAt - a.trashedAt).slice(offset, offset + limit);
      return send(res, {files: rows.map(f => fileJson(f, user))});
    }
    // --- arquivos ----------------------------------------------------------------------------
    if (seg[0] === 'files') return filesRoute(req, res, url, method, body, seg.slice(1), q);
    if (seg[0] === 'upload') return uploadRoute(req, res, url, method, body, raw, seg.slice(1), q);
    if (seg[0] === 'albums') return albumsRoute(req, res, method, body, seg.slice(1));
    fail(404, 'No such Nuvora endpoint');
  }

  function filesRoute(req, res, url, method, body, seg, q) {
    const user = requireSession(req);
    const ok = {ok: true};
    if (method === 'GET' && seg.length === 0) {
      const {limit, offset} = page(+q.get('limit'), +q.get('offset'));
      const term = (q.get('q') || '').trim();
      let rows, parent = null;
      const visible = f => f.trashedAt == null && (f.ownerId === user.id || state.shares.some(s => s.fileId === f.id && s.sharedWith === user.id));
      if (term) {
        rows = state.files.filter(f => visible(f) && f.name.toLowerCase().includes(term.toLowerCase())).sort((a, b) => a.name.localeCompare(b.name));
      } else if (q.get('favorites') === '1') {
        rows = state.files.filter(f => visible(f) && state.meta.has(`favorite:${user.id}:${f.id}`)).sort((a, b) => a.name.localeCompare(b.name));
      } else if (q.get('recent') === '1') {
        rows = state.files.filter(visible).sort((a, b) => b.createdAt - a.createdAt);
      } else if (q.get('parentId')) {
        parent = fileById(q.get('parentId')) || notFound('Pasta não encontrada');
        if (parent.trashedAt != null) notFound('Pasta não encontrada');
        if (parent.kind !== 'folder') apiFail(400, 'Não é uma pasta', 'INVALID_REQUEST');
        if (!effectivePermission(parent, user)) notFound('Pasta não encontrada');
        rows = state.files.filter(f => f.parentId === parent.id && f.trashedAt == null).sort((a, b) => (b.kind === 'folder') - (a.kind === 'folder') || a.name.localeCompare(b.name));
      } else {
        rows = state.files.filter(f => f.trashedAt == null && ((f.ownerId === user.id && !f.parentId) || state.shares.some(s => s.fileId === f.id && s.sharedWith === user.id)))
          .sort((a, b) => (b.kind === 'folder') - (a.kind === 'folder') || a.name.localeCompare(b.name));
      }
      return send(res, {files: rows.slice(offset, offset + limit).map(f => fileJson(f, user)), parent: parent ? fileJson(parent, user) : null});
    }
    if (method === 'POST' && seg.join('/') === 'mkdir') {
      const name = body.name;
      const nameError = validateName(name);
      if (nameError) apiFail(400, nameError, 'INVALID_REQUEST');
      const parentId = body.parentId || null;
      const parent = parentId ? resolveParentFolder(parentId, user.id) : null;
      if (duplicateName(user.id, parentId, name)) apiFail(409, 'Já existe um item com este nome', 'ALREADY_EXISTS');
      requireHd();
      const parentPath = parent ? parent.storagePath : userRootPrefix(user.id);
      const file = {id: newId(), ownerId: user.id, parentId, name, kind: 'folder', sha256: null, sizeBytes: 0, mime: null, storagePath: `${parentPath}/${name}`, trashedAt: null, createdAt: now(), updatedAt: now(), data: null};
      state.files.push(file);
      return send(res, {ok: true, id: file.id}, 201);
    }
    if (method === 'GET' && seg.length === 1) {
      const file = requireReadable(user, seg[0], false);
      return send(res, {...fileJson(file, user), downloadUrl: `/api/nuvora/files/${file.id}/download`});
    }
    if (method === 'GET' && seg.length === 2 && seg[1] === 'download') {
      const file = requireReadable(user, seg[0], true);
      if (file.kind !== 'file') apiFail(400, 'Pastas não podem ser baixadas', 'INVALID_REQUEST');
      requireHd();
      return sendFile(req, res, url, file.name, file.data || Buffer.alloc(0), file.mime || 'application/octet-stream');
    }
    if (method === 'POST' && seg.length === 2 && seg[1] === 'move') {
      const file = requireOwner(user, seg[0]);
      const newParentId = body.parentId || null;
      if (newParentId === file.parentId) return send(res, ok);
      if (newParentId) {
        resolveParentFolder(newParentId, user.id);
        const ancestors = ancestorsOf(newParentId);
        if (newParentId === file.id || ancestors.includes(file.id)) apiFail(400, 'Não é possível mover uma pasta para dentro dela mesma', 'INVALID_REQUEST');
      }
      if (duplicateName(user.id, newParentId, file.name)) apiFail(409, 'Já existe um item com este nome', 'ALREADY_EXISTS');
      requireHd();
      const oldPath = file.storagePath;
      const newParentPath = newParentId ? fileById(newParentId).storagePath : userRootPrefix(user.id);
      file.parentId = newParentId;
      file.storagePath = `${newParentPath}/${file.name}`;
      file.updatedAt = now();
      for (const child of state.files.filter(f => f.storagePath.startsWith(`${oldPath}/`))) {
        child.storagePath = file.storagePath + child.storagePath.slice(oldPath.length);
      }
      return send(res, ok);
    }
    if (method === 'POST' && seg.length === 2 && seg[1] === 'rename') {
      const file = requireOwner(user, seg[0]);
      const nameError = validateName(body.name);
      if (nameError) apiFail(400, nameError, 'INVALID_REQUEST');
      if (body.name === file.name) return send(res, ok);
      if (duplicateName(file.ownerId, file.parentId, body.name)) apiFail(409, 'Já existe um item com este nome', 'ALREADY_EXISTS');
      requireHd();
      const oldPath = file.storagePath;
      const parentPath = oldPath.split('/').slice(0, -1).join('/');
      file.name = body.name;
      file.storagePath = `${parentPath}/${body.name}`;
      file.updatedAt = now();
      for (const child of state.files.filter(f => f.storagePath.startsWith(`${oldPath}/`))) {
        child.storagePath = file.storagePath + child.storagePath.slice(oldPath.length);
      }
      return send(res, ok);
    }
    if (method === 'POST' && seg.length === 2 && seg[1] === 'favorite') {
      const file = fileById(seg[0]) || notFound('Arquivo não encontrado');
      if (file.trashedAt != null) notFound('Arquivo não encontrado');
      if (!effectivePermission(file, user)) notFound('Arquivo não encontrado');
      const favorite = body.favorite !== undefined ? !!body.favorite : true;
      if (favorite) state.meta.set(`favorite:${user.id}:${file.id}`, '1');
      else state.meta.delete(`favorite:${user.id}:${file.id}`);
      return send(res, {ok: true, favorite});
    }
    if (method === 'POST' && seg.length === 2 && seg[1] === 'trash') {
      const file = requireOwner(user, seg[0]);
      if (file.trashedAt != null) apiFail(409, 'Já está na lixeira', 'ALREADY_TRASHED');
      file.trashedAt = now();
      file.updatedAt = now();
      return send(res, ok);
    }
    if (method === 'POST' && seg.length === 2 && seg[1] === 'restore') {
      const file = requireOwner(user, seg[0]);
      if (file.trashedAt == null) apiFail(409, 'Não está na lixeira', 'NOT_IN_TRASH');
      const parent = file.parentId ? fileById(file.parentId) : null;
      const targetParent = parent && parent.trashedAt == null ? file.parentId : null;
      let name = file.name;
      if (duplicateName(user.id, targetParent, name)) {
        let n = 2;
        while (duplicateName(user.id, targetParent, `${file.name} (${n})`)) n++;
        name = `${file.name} (${n})`;
      }
      requireHd();
      const oldPath = file.storagePath;
      const parentPath = targetParent ? fileById(targetParent).storagePath : userRootPrefix(user.id);
      file.parentId = targetParent;
      file.name = name;
      file.storagePath = `${parentPath}/${name}`;
      file.trashedAt = null;
      file.updatedAt = now();
      for (const child of state.files.filter(f => f.storagePath.startsWith(`${oldPath}/`))) {
        child.storagePath = file.storagePath + child.storagePath.slice(oldPath.length);
      }
      return send(res, ok);
    }
    if (method === 'DELETE' && seg.length === 1) {
      const file = requireOwner(user, seg[0]);
      if (file.trashedAt == null) apiFail(409, 'Mova para a lixeira primeiro', 'NOT_IN_TRASH');
      requireHd();
      const prefix = `${file.storagePath}/`;
      const doomed = state.files.filter(f => f.ownerId === file.ownerId && (f.storagePath === file.storagePath || f.storagePath.startsWith(prefix)));
      const bytes = doomed.reduce((n, f) => n + (f.sizeBytes || 0), 0);
      for (const upload of state.uploads.filter(u => u.status === 'active' && doomed.some(d => d.id === u.parentId))) upload.status = 'aborted';
      state.files = state.files.filter(f => !doomed.includes(f));
      const owner = userById(file.ownerId);
      if (owner) owner.usedBytes = Math.max(0, owner.usedBytes - bytes);
      for (const key of [...state.meta.keys()].filter(k => k.endsWith(`:${file.id}`) && k.startsWith('favorite:'))) state.meta.delete(key);
      return send(res, ok);
    }
    fail(404, 'No such Nuvora endpoint');
  }

  function uploadRoute(req, res, url, method, body, raw, seg, q) {
    const user = requireSession(req);
    const ok = {ok: true};
    const loadUpload = id => {
      const upload = uploadById(id) || notFound('Upload não encontrado');
      if (upload.ownerId !== user.id) notFound('Upload não encontrado');
      return upload;
    };
    if (method === 'POST' && seg.join('/') === 'create') {
      const {filename, totalBytes, sha256} = body;
      const parentId = body.parentId || null;
      const nameError = validateName(filename);
      if (nameError) apiFail(400, nameError, 'INVALID_REQUEST');
      if (sha256 && !SHA256_RE.test(String(sha256).toLowerCase())) apiFail(400, 'sha256 inválido', 'INVALID_REQUEST');
      if (parentId) resolveParentFolder(parentId, user.id);
      const root = requireHd();
      const activeUser = state.uploads.filter(u => u.ownerId === user.id && u.status === 'active').length;
      const activeTotal = state.uploads.filter(u => u.status === 'active').length;
      if (activeUser >= 2 || activeTotal >= 4) apiFail(409, 'Uploads ativos demais', 'TOO_MANY_UPLOADS');
      const reserved = state.uploads.filter(u => u.ownerId === user.id && u.status === 'active').reduce((n, u) => n + u.totalBytes, 0);
      if (!Number.isInteger(totalBytes) || totalBytes <= 0) apiFail(400, 'Tamanho total inválido', 'INVALID_TOTAL');
      const fat = ['vfat', 'fat32', 'fat', 'msdos'].includes(String(state.volumes[0].filesystem || '').toLowerCase());
      if (fat && totalBytes > 4294967295) apiFail(413, 'O arquivo é grande demais para esta unidade', 'FILE_TOO_LARGE');
      if (user.quotaBytes > 0 && user.usedBytes + reserved + totalBytes > user.quotaBytes) apiFail(413, 'Cota excedida', 'QUOTA_EXCEEDED');
      if (totalBytes > root.usableSpace) apiFail(507, 'Espaço insuficiente na unidade', 'NOT_ENOUGH_SPACE');
      if (duplicateName(user.id, parentId, filename)) apiFail(409, 'Já existe um item com este nome', 'ALREADY_EXISTS');
      const upload = {id: newId(), ownerId: user.id, filename, parentId, totalBytes, offset: 0, sha256Expected: sha256 || null, status: 'active', createdAt: now(), updatedAt: now(), expiresAt: now() + UPLOAD_TTL_MS, data: Buffer.alloc(0), hash: crypto.createHash('sha256')};
      state.uploads.push(upload);
      return send(res, {uploadId: upload.id, offset: 0, totalBytes}, 201, {'Upload-Offset': '0', 'Upload-Length': String(totalBytes), 'Tus-Resumable': '1.0.0'});
    }
    if (method === 'PATCH' && seg.length === 1) {
      const upload = loadUpload(seg[0]);
      if (upload.status !== 'active') apiFail(409, 'O upload não está ativo', upload.status === 'expired' ? 'UPLOAD_EXPIRED' : 'UPLOAD_NOT_ACTIVE');
      const offsetHeader = req.headers['upload-offset'] === undefined ? null : Number(req.headers['upload-offset']);
      if (offsetHeader === null || !Number.isInteger(offsetHeader) || offsetHeader < 0) apiFail(400, 'Falta o cabeçalho Upload-Offset', 'INVALID_OFFSET');
      if (offsetHeader !== upload.offset) {
        return send(res, {error: 'O deslocamento não confere', code: 'OFFSET_MISMATCH'}, 409, {'Upload-Offset': String(upload.offset), 'Tus-Resumable': '1.0.0'});
      }
      if (!raw.length) apiFail(400, 'Tamanho de bloco inválido', 'INVALID_CHUNK_LENGTH');
      if (raw.length > upload.totalBytes - upload.offset) apiFail(413, 'O bloco passa do tamanho total', 'CHUNK_BEYOND_TOTAL');
      requireHd();
      upload.hash.update(raw);
      upload.data = Buffer.concat([upload.data, raw]);
      upload.offset += raw.length;
      upload.updatedAt = now();
      return send(res, Buffer.alloc(0), 204, {'Upload-Offset': String(upload.offset), 'Tus-Resumable': '1.0.0'});
    }
    if (method === 'HEAD' && seg.length === 1) {
      const upload = loadUpload(seg[0]);
      if (upload.status !== 'active') apiFail(404, 'O upload não está ativo', 'UPLOAD_NOT_ACTIVE');
      return send(res, Buffer.alloc(0), 200, {'Upload-Offset': String(upload.offset), 'Upload-Length': String(upload.totalBytes), 'Tus-Resumable': '1.0.0'});
    }
    if (method === 'POST' && seg.length === 2 && seg[1] === 'complete') {
      const upload = loadUpload(seg[0]);
      if (upload.status !== 'active') apiFail(409, 'O upload não está ativo', 'UPLOAD_NOT_ACTIVE');
      if (upload.offset !== upload.totalBytes) apiFail(409, 'O upload está incompleto', 'UPLOAD_INCOMPLETE');
      requireHd();
      const sha256 = upload.hash.digest('hex');
      if (upload.sha256Expected && upload.sha256Expected.toLowerCase() !== sha256) {
        upload.status = 'aborted';
        upload.data = Buffer.alloc(0);
        apiFail(422, 'O checksum não confere', 'CHECKSUM_MISMATCH');
      }
      const parent = upload.parentId ? fileById(upload.parentId) : null;
      if (upload.parentId && (!parent || parent.kind !== 'folder' || parent.ownerId !== user.id || parent.trashedAt != null)) apiFail(409, 'A pasta pai não está disponível', 'CONFLICT');
      if (duplicateName(user.id, upload.parentId, upload.filename)) apiFail(409, 'Já existe um item com este nome', 'ALREADY_EXISTS');
      const duplicateOf = state.files.find(f => f.ownerId === user.id && f.sha256 === sha256 && f.sizeBytes === upload.totalBytes && f.kind === 'file' && f.trashedAt == null)?.id;
      const parentPath = parent ? parent.storagePath : userRootPrefix(user.id);
      const file = {id: newId(), ownerId: user.id, parentId: upload.parentId, name: upload.filename, kind: 'file', sha256, sizeBytes: upload.totalBytes, mime: mimeOf(upload.filename), storagePath: `${parentPath}/${upload.filename}`, trashedAt: null, createdAt: now(), updatedAt: now(), data: upload.data};
      state.files.push(file);
      user.usedBytes += upload.totalBytes;
      upload.status = 'complete';
      upload.updatedAt = now();
      return send(res, {ok: true, fileId: file.id, ...(duplicateOf ? {duplicateOf} : {})}, 201);
    }
    if (method === 'DELETE' && seg.length === 1) {
      const upload = loadUpload(seg[0]);
      if (upload.status === 'complete') apiFail(409, 'O upload já está completo', 'UPLOAD_NOT_ACTIVE');
      upload.status = 'aborted';
      upload.data = Buffer.alloc(0);
      upload.updatedAt = now();
      return send(res, ok);
    }
    fail(404, 'No such Nuvora endpoint');
  }

  function albumsRoute(req, res, method, body, seg) {
    const user = requireSession(req);
    const ok = {ok: true};
    const requireAlbum = id => {
      const album = albumById(id) || notFound('Álbum não encontrado');
      if (album.ownerId === user.id) return album;
      if (state.meta.get(`album_share:${id}:${user.id}`)) return album;
      return notFound('Álbum não encontrado');
    };
    const requireAlbumOwner = id => {
      const album = albumById(id) || notFound('Álbum não encontrado');
      if (album.ownerId !== user.id) apiFail(403, 'Só o dono do álbum pode fazer isto', 'FORBIDDEN');
      return album;
    };
    if (method === 'GET' && seg.length === 0) {
      const sharedIds = [...state.meta.keys()]
        .filter(k => k.startsWith('album_share:') && k.endsWith(`:${user.id}`))
        .map(k => k.split(':')[1]);
      const rows = [...state.albums.filter(a => a.ownerId === user.id), ...state.albums.filter(a => sharedIds.includes(a.id))]
        .filter((a, i, all) => all.findIndex(x => x.id === a.id) === i);
      return send(res, {albums: rows.map(a => albumJson(a, user))});
    }
    if (method === 'POST' && seg.length === 0) {
      const nameError = validateName(body.name);
      if (nameError) apiFail(400, nameError, 'INVALID_REQUEST');
      const album = {id: newId(), ownerId: user.id, name: String(body.name).trim(), coverFileId: null, files: [], createdAt: now(), updatedAt: now()};
      state.albums.push(album);
      return send(res, {ok: true, id: album.id}, 201);
    }
    if (method === 'GET' && seg.length === 1) {
      const album = requireAlbum(seg[0]);
      const files = album.files.map(id => fileById(id)).filter(f => f && f.trashedAt == null).map(f => fileJson(f, user));
      return send(res, {...albumJson(album, user), files});
    }
    if (method === 'POST' && seg.length === 2 && seg[1] === 'files') {
      const album = requireAlbumOwner(seg[0]);
      const file = fileById(body.fileId) || notFound('Arquivo não encontrado');
      if (file.trashedAt != null) notFound('Arquivo não encontrado');
      if (!effectivePermission(file, user)) notFound('Arquivo não encontrado');
      if (album.files.includes(file.id)) apiFail(409, 'O arquivo já está no álbum', 'ALREADY_EXISTS');
      album.files.push(file.id);
      if (!album.coverFileId) album.coverFileId = file.id;
      return send(res, ok);
    }
    if (method === 'DELETE' && seg.length === 3 && seg[1] === 'files') {
      const album = requireAlbumOwner(seg[0]);
      const at = album.files.indexOf(seg[2]);
      if (at < 0) notFound('O arquivo não está no álbum');
      album.files.splice(at, 1);
      return send(res, ok);
    }
    if (method === 'POST' && seg.length === 2 && seg[1] === 'share') {
      requireAlbumOwner(seg[0]);
      if (!['view', 'download'].includes(body.permission)) apiFail(400, 'A permissão deve ser view ou download', 'INVALID_REQUEST');
      if (!userById(body.userId)) notFound('Usuário não encontrado');
      state.meta.set(`album_share:${seg[0]}:${body.userId}`, body.permission);
      return send(res, ok);
    }
    if (method === 'DELETE' && seg.length === 2 && seg[1] === 'share') {
      requireAlbumOwner(seg[0]);
      state.meta.delete(`album_share:${seg[0]}:${body.userId}`);
      return send(res, ok);
    }
    fail(404, 'No such Nuvora endpoint');
  }

  function mimeOf(name) {
    const ext = name.split('.').pop()?.toLowerCase();
    return {jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', webp: 'image/webp', gif: 'image/gif', mp4: 'video/mp4', webm: 'video/webm', mp3: 'audio/mpeg', wav: 'audio/wav', pdf: 'application/pdf', txt: 'text/plain'}[ext] || 'application/octet-stream';
  }

  return {handle, state};
}

module.exports = {createNuvora};
