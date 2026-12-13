// Aviso de atualização do Nuvora: manifesto público do dono (repo privado,
// sem GitHub Releases), comparador puro idêntico nos dois apps, aviso
// dispensável no painel/app do servidor e no celular. A lógica de
// versão/manifesto em si é testada em JVM (NuvoraUpdateCoreTest nos dois
// módulos); aqui ficam as garantias de integração entre as peças.
"use strict";
const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

const root = path.join(__dirname, "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

const MANIFEST_URL = "https://jobville-site.vercel.app/nuvora/versao.json";
const serverCore = read("app/src/main/java/dev/homedroid/NuvoraUpdateCore.kt");
const mobileCore = read("mobile/src/main/java/dev/nuvora/mobile/NuvoraUpdateCore.kt");

test("os dois apps leem o mesmo manifesto, de uma constante única", () => {
  for (const core of [serverCore, mobileCore]) {
    assert.ok(core.includes(`const val MANIFEST_URL = "${MANIFEST_URL}"`));
    assert.equal(core.split("MANIFEST_URL =").length - 1, 1, "uma constante só, fácil de trocar");
  }
  // Cópias idênticas (só muda o pacote): comparador não diverge entre apps.
  const strip = (s) => s.replace(/^package .*$/m, "");
  assert.equal(strip(serverCore), strip(mobileCore));
});

test("servidor não busca atualização no GitHub (repo privado)", () => {
  const updater = read("app/src/main/java/dev/homedroid/Updater.kt");
  assert.doesNotMatch(updater, /api\.github\.com|releases\?per_page/);
  assert.match(updater, /NuvoraUpdateCore\.MANIFEST_URL/);
  assert.match(updater, /fun maybeCheckAsync/);
  assert.match(updater, /fun dismiss/);
  // Instalador reaproveitado: confere pacote, assinatura e downgrade.
  assert.match(updater, /info\.packageName != ctx\.packageName/);
  assert.match(updater, /theirs != ours/);
  // Falha do manifesto é silenciosa: nenhum erro de verificação visível.
  assert.match(updater, /"checkError", JSONObject\.NULL/);
});

test("servidor verifica 1x/dia e ao abrir o painel; aviso é dispensável", () => {
  assert.match(serverCore, /CHECK_EVERY_MS = 24 \* 3600_000L/);
  assert.match(serverCore, /SNOOZE_MS = 7 \* 24 \* 3600_000L/);
  const service = read("app/src/main/java/dev/homedroid/ServerService.kt");
  assert.match(service, /Updater\.maybeCheckAsync\(this\)/);
  const dashboardKt = read("app/src/main/java/dev/homedroid/Dashboard.kt");
  assert.match(dashboardKt, /"update", "dismiss"/);
  const html = read("app/src/main/assets/dashboard.html");
  assert.match(html, /Nova versão do Nuvora disponível/);
  assert.match(html, /data-act="updDismiss"[^>]*>Lembrar depois/);
  assert.match(html, /Baixar e instalar/);
  // Selo some no "lembrar depois"; caixa de Ajustes continua mostrando.
  assert.match(html, /const show = !!u\?\.available && !u\?\.dismissed/);
  const main = read("app/src/main/java/dev/homedroid/MainActivity.kt");
  assert.match(main, /Updater\.pendingNotice\(this\)/);
  assert.match(main, /R\.string\.home_update_later/);
  assert.match(read("app/src/main/res/values-pt-rBR/strings.xml"),
    /home_update_title">Nova versão do Nuvora disponível/);
});

test("celular avisa do app e do servidor desatualizado, dispensável", () => {
  const notice = read("mobile/src/main/java/dev/nuvora/mobile/UpdateNotice.kt");
  assert.match(notice, /NuvoraUpdateCore\.MANIFEST_URL/);
  assert.match(notice, /manifest\.celular/);
  assert.match(notice, /manifest\.servidor/);
  assert.match(notice, /status\.version, status\.build/);
  assert.match(notice, /R\.string\.update_download/);
  assert.match(notice, /R\.string\.update_later/);
  assert.match(read("mobile/src/main/java/dev/nuvora/mobile/MainActivity.kt"),
    /UpdateNotice\.checkOnOpen\(this\)/);
  assert.match(read("mobile/src/main/java/dev/nuvora/mobile/FilesActivity.kt"),
    /UpdateNotice\.checkOnOpen\(this\) \{[^}]*client\.status\(\)/);
  const pt = read("mobile/src/main/res/values-pt-rBR/strings.xml");
  assert.match(pt, /update_title">Nova versão do Nuvora disponível/);
  assert.match(pt, /update_server_title">O servidor está desatualizado/);
  assert.match(pt, /update_later">Lembrar depois/);
});

test("status do servidor informa o build para o celular comparar", () => {
  assert.match(read("app/src/main/java/dev/homedroid/NuvoraApi.kt"), /\.put\("build", appBuild\(\)\)/);
  assert.match(read("mobile/src/main/java/dev/nuvora/mobile/Models.kt"),
    /build = json\.optLong\("build", 0L\)/);
});

test("exemplo de versao.json é válido e não gera aviso como está", () => {
  const example = JSON.parse(read("docs/exemplo-versao.json"));
  const versionOf = (rel) => {
    const gradle = read(rel);
    return {
      versionName: gradle.match(/versionName = "([^"]+)"/)[1],
      versionCode: Number(gradle.match(/versionCode = (\d+)/)[1]),
    };
  };
  const server = versionOf("app/build.gradle.kts");
  const mobile = versionOf("mobile/build.gradle.kts");
  assert.deepEqual(
    { versao: example.servidor.versao, build: example.servidor.build },
    { versao: server.versionName, build: server.versionCode },
  );
  assert.deepEqual(
    { versao: example.celular.versao, build: example.celular.build },
    { versao: mobile.versionName, build: mobile.versionCode },
  );
  for (const side of [example.servidor, example.celular]) {
    assert.match(side.url, /^https:\/\//);
    assert.ok(side.notas.length > 0);
  }
  const docs = read("docs/atualizacoes.md");
  assert.ok(docs.includes(MANIFEST_URL));
  assert.match(docs, /nuvora\/versao\.json/);
  assert.match(docs, /Publicar uma atualização/);
});

test("mock do painel simula dismissed/checking e a rota de lembrar depois", async () => {
  const fixtures = read("tests/dashboard-mock/fixtures.cjs");
  assert.match(fixtures, /dismissed: !!u\.dismissed, checking: false/);
  assert.match(read("tests/dashboard-mock/server.cjs"), /action === 'update\/dismiss'/);
});
