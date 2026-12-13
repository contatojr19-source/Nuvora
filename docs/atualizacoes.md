# Aviso de atualização do Nuvora

Os dois apps avisam quando há versão nova, sem depender do GitHub (o
repositório é privado, então Releases/API sem token não servem ao usuário
final). A fonte da versão é um **manifesto JSON público e gratuito** sob
controle do dono:

```
https://jobville-site.vercel.app/nuvora/versao.json
```

É o site que o dono já mantém na Vercel — nenhum serviço novo, nenhum custo.
A URL fica numa constante única em cada app (`MANIFEST_URL` em
`NuvoraUpdateCore.kt`, cópia idêntica no servidor e no celular); para trocar
de hospedagem, mude a constante nos dois e gere APKs novos.

## Como o aviso aparece

- **Servidor (TV Box/celular):** verifica o manifesto **1 vez por dia** em
  segundo plano e também ao abrir o painel (se já venceu o dia). Havendo
  versão maior, aparece o aviso “Nova versão do Nuvora disponível” no app do
  servidor e no painel (selo no menu + caixa em **Ajustes**), com botão
  **Baixar e instalar** e **Lembrar depois** (esconde o aviso daquela versão
  por 7 dias; em Ajustes continua instalável a qualquer momento). A
  instalação confere pacote, assinatura e downgrade antes de entregar ao
  Android, como já fazia.
- **Celular:** ao abrir, verifica o manifesto e avisa de versão nova do app
  do celular e também se o **servidor conectado estiver desatualizado**
  (compara com a versão/build de `GET /api/nuvora/status`). Diálogo com
  **Baixar** (abre o link do APK no navegador) e **Lembrar depois** (7 dias,
  prazo separado para celular e servidor).
- **Sem manifesto, sem rede ou JSON ilegível:** nenhum aviso e nenhum erro
  visível — o app segue normal e tenta de novo no dia seguinte (servidor) ou
  na próxima abertura (celular). Nenhum dado do aparelho/usuário vai na
  verificação, só nome e versão do app no `User-Agent`.

A comparação usa o `build` (versionCode) quando os dois lados o têm; sem
ele, compara a versão (`1.10.0` > `1.9.0`; final ganha do beta).

## Formato do manifesto

```json
{
  "servidor": {
    "versao": "1.3.0",
    "build": 13000,
    "url": "https://jobville-site.vercel.app/nuvora/nuvora-servidor-1.3.0.apk",
    "notas": "O que mudou, em português, uma frase por linha."
  },
  "celular": {
    "versao": "1.1.0",
    "build": 11000,
    "url": "https://jobville-site.vercel.app/nuvora/nuvora-celular-1.1.0.apk",
    "notas": "O que mudou, em português."
  }
}
```

Regras que os apps aplicam (entrada fora disso é ignorada, sem aviso):

- `versao`: obrigatória, formato `1.2.3` (pode ter `-beta` no fim).
- `build`: versionCode do APK (`servidor` hoje 12000, `celular` 10000).
  **Sempre aumente** junto com a versão — é ele que manda na comparação.
- `url`: link **direto e público** do APK, obrigatoriamente `https://`.
  Quem tiver o link baixa o APK: não coloque nada além do instalador.
- `notas`: texto curto em pt-BR mostrado no aviso (opcional).
- Um dos lados pode faltar: só o outro avisa.

Exemplo pronto para subir, com as versões atuais (subir como está não gera
aviso nenhum): [`docs/exemplo-versao.json`](exemplo-versao.json).

## Onde o manifesto fica hospedado (criar uma vez)

No repositório do site da Vercel (`jobville-site`), crie a pasta `nuvora/`
na raiz e coloque o arquivo como `nuvora/versao.json`. O build do site copia
a pasta para o publicado, então o endereço passa a ser
`https://jobville-site.vercel.app/nuvora/versao.json`. **Não apague essa
pasta em deploys futuros do site** — sem ela, os avisos param (em silêncio).

Os APKs podem ficar na mesma pasta (`nuvora/nuvora-servidor-1.3.0.apk`),
desde que o tamanho caiba no plano da Vercel; o `url` do manifesto pode
apontar para qualquer link público direto (outra hospedagem gratuita serve),
sem mudar os apps.

## Publicar uma atualização (passo a passo)

1. Gere o(s) APK(s) novo(s) com `versionName` e `versionCode` maiores
   (`app/build.gradle.kts` para o servidor, `mobile/build.gradle.kts` para o
   celular) e a **mesma chave de assinatura** de sempre — o servidor recusa
   APK de outra chave, e o Android também.
2. Suba o(s) APK(s) para um link público direto (ex.: pasta `nuvora/` do
   site) e confira que o link baixa o arquivo sem login.
3. Atualize `nuvora/versao.json` no site: `versao`, `build`, `url` e `notas`
   do lado que mudou (mantenha o outro lado como está). **Só depois** do APK
   no ar — manifesto apontando para APK inexistente gera aviso com download
   quebrado.
4. Abra `https://jobville-site.vercel.app/nuvora/versao.json` no navegador e
   confira o JSON publicado.
5. Pronto: o celular avisa na próxima abertura; o servidor, em até 1 dia, ao
   abrir o painel, ou na hora pelo botão **Verificar agora** em Ajustes.

Para **despublicar** um aviso, volte `versao`/`build` para os valores
instalados (ou apague o lado do JSON): os apps param de avisar na próxima
verificação. Quem já baixou continua com o APK — não há downgrade.

## Segurança, em uma frase

Mesmo se alguém adulterar o manifesto, o servidor só instala APK do próprio
pacote assinado com a mesma chave, e no celular o download é manual pelo
navegador; o risco real é só um aviso falso com link para outro arquivo —
por isso o manifesto fica sob controle do dono e o `url` exige HTTPS.
