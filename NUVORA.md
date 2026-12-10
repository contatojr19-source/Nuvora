# Nuvora — nuvem familiar privada (derivado do Homedroid)

O Nuvora é uma nuvem familiar privada para até 4 pessoas, construída sobre o
[Homedroid](https://github.com/sudiptacmd/homedroid) 1.2.0 (branch
`nuvora-development` deste repositório). Roda num TV Box Android com um HD USB
como armazenamento; sem mensalidade e sem armazenamento externo obrigatório.

## Licença

O Homedroid é licenciado sob a **GNU General Public License v3.0**; o Nuvora,
como obra derivada, também é **GPL-3.0** (ver `LICENSE`). Os créditos ao
Homedroid e o `THIRD_PARTY.md` foram preservados. Quem receber o APK tem
direito ao código-fonte correspondente — a família conta como distribuição.

## Modificações em relação ao Homedroid 1.2.0

### Fase 2 — contas, autorização, arquivos e uploads resumíveis
- **Contas multiusuário** (`NuvoraAuthCore.kt`, `NuvoraAuth.kt`): administrador
  criado só no setup local; convites individuais com expiração; papéis
  admin/membro definidos no servidor; senhas com PBKDF2-HMAC-SHA256
  (210.000 iterações, salt individual); sessões revogáveis de 30 dias;
  rate limiting e CSRF reutilizando o `AuthSecurity` do Homedroid.
- **Banco SQLite próprio** (`NuvoraStore.kt`, `NuvoraDbCore.kt`):
  `nuvora/nuvora.sqlite` com usuários, convites, sessões, arquivos, álbuns,
  compartilhamentos, uploads, auditoria e metadados.
- **Arquivos** (`NuvoraFilesCore.kt`, `NuvoraFiles.kt`): pastas, busca,
  favoritos, recentes, lixeira com retenção de 30 dias, álbuns e
  compartilhamento. O administrador nunca lê arquivos privados pela interface.
- **Upload resumível estilo TUS** (`NuvoraUploadCore.kt`, `NuvoraUpload.kt`):
  sessões por usuário, offsets validados, checksum SHA-256, publicação só
  após verificação, deduplicação por hash dentro da conta.
- **Assistente inicial** (`NuvoraSetupCore.kt`, `NuvoraSetup.kt`,
  `assets/nuvora/setup.html`): diagnóstico de hardware/HD, seleção do HD,
  criação do administrador, QR de pareamento. Não formata o HD nem apaga
  arquivos automaticamente.
- **Manutenção** (`NuvoraMaintenanceCore.kt`, `NuvoraMaintenance.kt`):
  expiração de uploads, purga da lixeira, backup do banco, alerta de disco.
- **API** (`NuvoraApi.kt`): rotas `/api/nuvora/*` e páginas `/nuvora/*`, com
  auth própria, separadas do painel do Homedroid (`Dashboard.kt`: só o desvio
  de rota e o `close()`; `ServerService.kt`: só o agendamento da manutenção).
- **Web da família — esqueleto** (`assets/nuvora/login.html`): login mínimo.
  O Drive/Fotos completo é a Fase 3.

### Correções ao upstream incluídas neste branch
- `apps_setup_login_restarting`: a string era referenciada em
  `AppsActivity.kt` e existia em ar/zh-TW/es, mas faltava no catálogo EN e no
  PT-BR. Adicionada nos dois.
- Traduções das 22 chaves `nuvora_*` para árabe, chinês tradicional e
  espanhol (paridade exigida por `tests/i18n.test.cjs`).

## O que ainda não foi validado no hardware

Nenhum teste físico foi feito: 72h sem HDMI, retorno de energia/Wi-Fi, HD
removido/cheio, filesystem real do HD, ABI/SoC/RAM reais do TV Box, Safari no
iPhone em 5G e 4 contas simultâneas. Nada de promessa de estabilidade sem
validação física.
