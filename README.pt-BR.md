<div align="center">

# PocketVPS

**Transforme qualquer celular Android num pequeno servidor Docker, sem root, sem KVM e sem virtualização.**

[Baixar o APK](https://github.com/in100tiva/pocketvps/releases/latest) · [English](README.md) · [Licenças de terceiros](THIRD_PARTY_NOTICES.md)

<img src="docs/preview.png" alt="App PocketVPS: tela inicial do servidor, controles de um serviço e formulário de novo serviço" width="100%">

</div>

O PocketVPS roda imagens Docker de verdade (Alpine, Debian, Python, Node…) num celular Android comum e expõe uma API compatível com o Docker. Você controla tudo pela tela do próprio app ou do computador, com o `docker` e o `docker compose` oficiais.

Ele não precisa de root, de `/dev/kvm` nem de hipervisor: os containers rodam em espaço de usuário pelo [PRoot](https://github.com/termux/proot). Por isso funciona até em celulares baratos, cujo kernel não tem virtualização nenhuma.

## O que dá para fazer

- **Hospedar serviços pequenos num celular antigo:** um site, uma API, um bot, uma tarefa agendada, um painel.
- **Usar `docker run`, `docker exec -it`, `docker cp`, `docker logs -f`** e **`docker compose up`** contra o celular.
- **Manter serviços no ar 24/7:** os containers reiniciam se caírem e voltam depois de reiniciar o celular.
- **Publicar um serviço no seu domínio** com um Cloudflare Tunnel gratuito (veja [Domínio público para qualquer serviço](#domínio-público-para-qualquer-serviço)).

Validado com o Docker CLI 29 e o Docker Compose v5 oficiais num Samsung Galaxy A07 (Android 16, arm64, sem KVM).

## Instalar

1. **Baixe** o `PocketVPS-<versão>.apk` da [última versão](https://github.com/in100tiva/pocketvps/releases/latest), direto no celular.
2. **Permita instalar pelo navegador** quando o Android pedir. O Play Protect pode avisar, porque o app usa uma API antiga do Android; veja o [motivo](#por-que-targetsdk-28).
3. **Abra o PocketVPS.** O servidor liga sozinho e fica ativo como serviço em primeiro plano.
4. **Toque em "Manter ligado"** para o Android não desligar o app com a tela apagada.
5. **Só no Android 12 ou mais novo**, rode isto uma vez num computador com `adb`. O comando impede o Android de matar processos de fundo que rodam por muito tempo:
   ```sh
   adb shell settings put global settings_enable_monitor_phantom_procs false
   ```

Compatível com Android 8.0+ em arm64, armv7 ou x86_64.

## Usar pelo celular

| Seu servidor | Um serviço | Novo serviço |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home.png" alt="Tela inicial com dois serviços no ar" width="240"> | <img src="docs/screenshots/service.png" alt="Painel do serviço: desligar, atividade, terminal, apagar" width="240"> | <img src="docs/screenshots/new-service.png" alt="Formulário para criar um serviço a partir de uma imagem" width="240"> |

- **Serviços:** crie um serviço a partir de uma imagem pronta (por exemplo `python:3.13-slim`), com um comando opcional. Dá para ligar e desligar, ver a atividade (logs), abrir um terminal dentro dele ou apagar.
- **Baixados:** as imagens que já estão no celular.
- **Permitir acesso pelo Wi‑Fi:** libera a API para outros aparelhos da sua rede.

## Usar pelo computador

1. No app, toque em **Conectar o PC** e copie a **configuração do Docker** para o `~/.docker/config.json` do computador:
   ```json
   { "HttpHeaders": { "X-PocketVPS-Token": "<token que aparece no app>" } }
   ```
   Toda requisição precisa desse token. Não compartilhe.
2. Aponte o CLI para o celular:
   - **Pelo Wi‑Fi:** ligue **Permitir acesso pelo Wi‑Fi** no app e use `DOCKER_HOST=tcp://<ip-do-celular>:2375`.
   - **Pelo cabo USB:** rode o [`pvtunnel`](https://github.com/in100tiva/pocketvps/releases/latest) no computador e use `DOCKER_HOST=tcp://127.0.0.1:2375`. O `adb forward` puro perde a saída quando a conexão TCP é fechada pela metade, e o `pvtunnel` resolve isso.
3. Use o Docker normalmente:
   ```sh
   docker run -d --name web --restart always -p 8080:8080 python:3-alpine python -m http.server 8080
   docker logs -f web
   docker exec -it web sh
   docker compose up -d
   ```
   Depois abra `http://<ip-do-celular>:8080` em qualquer aparelho do mesmo Wi‑Fi.

## Domínio público para qualquer serviço

O celular costuma ficar atrás do roteador ou do NAT da operadora, então não tem IP público. O **Cloudflare Tunnel** resolve isso: um conector no celular abre uma conexão de *saída* até a Cloudflare, que passa a servir o seu domínio com HTTPS. Não é preciso abrir porta, e é grátis. O **Cloudflare Access (Zero Trust)** ainda pode colocar uma tela de login na frente do que não deve ficar aberto.

Você precisa de uma conta Cloudflare com o seu domínio nela.

1. **Crie um túnel.** Em [one.dash.cloudflare.com](https://one.dash.cloudflare.com), vá em **Networks → Tunnels → Create a tunnel → Cloudflared** e dê um nome (ex.: `pocketvps`). Copie o **token**: o texto longo depois de `--token` (ou de `service install`) no comando de instalação.
2. **Rode o conector no celular**, como um container que volta depois de reiniciar. Coloque o token numa variável de ambiente, para ele não ficar no histórico do terminal:
   ```sh
   export TUNNEL_TOKEN=eyJ...        # PowerShell: $env:TUNNEL_TOKEN = "eyJ..."
   docker run -d --name tunnel --restart always -e TUNNEL_TOKEN cloudflare/cloudflared:latest tunnel --no-autoupdate run
   ```
   O painel mostra o túnel como **Íntegro** quando o celular conecta.
3. **Publique um endereço.** Em **Rotas → Adicionar rota → Aplicativo publicado** do túnel, preencha:
   - **Hostname:** um subdomínio, como `app.exemplo.com`.
   - **Serviço:** `http://127.0.0.1:<porta>`, a porta em que o seu container escuta.

   Todos os containers do PocketVPS usam a rede do celular, então o destino é sempre `127.0.0.1`. Crie uma rota por serviço. Um túnel atende todos, e as rotas valem de cima para baixo.
4. **Proteja com login (opcional, recomendado para painéis e agentes de IA).** Vá em **Zero Trust → Access → Aplicativos → Adicionar → Auto-hospedado**:
   - adicione o mesmo hostname;
   - crie uma política com **Ação: Permitir** e **Incluir → E-mails** com o seu endereço.

   Quem acessar passa antes pelo login da Cloudflare, com um código de uso único por e-mail. Em novembro de 2026, a Cloudflare pede um método de pagamento até no plano gratuito do Zero Trust (US$ 0 para até 50 usuários).

   Se for proteger um hostname que já está público, crie o Access **antes** da rota, para o serviço nunca ficar exposto sem proteção.

Dicas:
- **Portas:** use portas **≥ 1024**. O Android não deixa apps usarem portas abaixo disso.
- **WebSocket e SSE:** funcionam pelo túnel.
- **Vários apps:** um mesmo aplicativo do Access pode cobrir vários hostnames.

Um exemplo completo está em [`deploy/harness`](deploy/harness): um agente de IA (DeepSeek Harness + o navegador Obscura), publicado em `harness.exemplo.com` atrás do Access, com visualização ao vivo do navegador do agente.

## Limites, sem rodeios

- **Sem isolamento entre containers:** não há namespaces nem cgroups, e tudo roda com o usuário do app. Também não há limite de CPU ou RAM. É um servidor **pessoal**, não para vários usuários.
- **Só rede do celular:** o `-p` é aceito e ignorado, porque os serviços escutam direto nas portas do celular (≥ 1024).
- **Desempenho:** a CPU fica perto da velocidade nativa. I/O pesado e programas que fazem muitas chamadas de sistema ficam mais lentos, porque cada syscall passa pelo ptrace.
- **Disco:** cada container recebe uma cópia extraída da imagem (não há overlayfs).
- **Sem suporte:** `docker build`, volumes `:ro`, `docker cp -a` e o `ports:` do compose (ignorado).
- **Algumas imagens não rodam:** o que exige recurso real de kernel (systemd, iptables, Docker-in-Docker, montar sistemas de arquivos) não funciona.

### Por que targetSdk 28

Desde o Android 10, apps com API 29+ não podem executar arquivos da própria pasta de dados, e é exatamente assim que o PRoot roda os programas dos containers. Por isso o PocketVPS usa a API 28, como o Termux fora da Play Store, e é distribuído aqui como APK em vez de estar no Google Play.

## Como funciona

```
docker CLI / tela do app ──HTTP + token──▶ DockerApi (Kotlin, :2375)        pvtunnel (USB, aguenta half-close)
                                               │
                                            Engine ── Registry (pull OCI, sha256 conferido) ── Docker Hub / ghcr / quay
                                               │
                                   TarLayer (layers + whiteouts → um rootfs por container)
                                               │
                          libproot.so (ptrace, root falso) ──▶ processos do container   libpvpty.so (TTY real no -it)
```

- **Pull:** OCI Distribution com autenticação por token bearer (RFC 6750), escolha da imagem certa para a arquitetura do celular e sha256 conferido em cada blob.
- **Layers:** tar/gzip com nomes longos PAX/GNU, symlinks, hardlinks e whiteouts. Toda escrita fica confinada ao rootfs do container, com proteção contra path traversal e fuga por symlink.
- **Subconjunto da Docker Engine API v1.41:**
  - **Containers:** create/start/stop/kill/restart/rm, wait, attach, exec, resize, logs, rename, archive (`docker cp`);
  - **Imagens:** listar, baixar, apagar;
  - **Volumes e redes:** volumes, redes (DNS via `/etc/hosts`), eventos, filtros, labels;
  - **Healthchecks.** Com a label `pocketvps.autoheal=true`, um container que fica unhealthy é reiniciado pela política de reinício (o Docker nunca faz isso sozinho).
- **Sempre ligado:** serviço em primeiro plano com wake lock, política de reinício com backoff e início automático no boot.
- **Vigia de memória:** quando a RAM fica baixa, o processo auxiliar mais pesado (um navegador headless, um build) é encerrado antes que o Android feche o app inteiro. O processo principal de um container nunca é encerrado.

## Compilar a partir do código

Requisitos:
- JDK 17+;
- Android SDK (platform 35, build-tools 34);
- Go 1.22+, só para recompilar o helper de PTY ou o `pvtunnel`.

```sh
./gradlew testDebugUnitTest assembleRelease          # APK em app/build/outputs/apk/release/
go build -C tools/pvtunnel -o pvtunnel .             # túnel USB para o computador
pwsh tools/build_pty.ps1                             # recompila app/src/main/jniLibs/*/libpvpty.so
```

Para assinar a versão de release, defina `PV_KEYSTORE`, `PV_KEYSTORE_PASSWORD`, `PV_KEY_ALIAS` e `PV_KEY_PASSWORD`. Sem elas, o build usa a chave de debug. As versões publicadas são compiladas e assinadas pelo [workflow de release](.github/workflows/release.yml).

## Segurança

Leia o [SECURITY.md](SECURITY.md) antes de expor a API para fora do celular.

## Licença

[Apache-2.0](LICENSE) para o código do PocketVPS. O PRoot (GPL-2.0), o talloc (LGPL-3.0) e o libandroid-shmem (BSD-3-Clause) embutidos mantêm as licenças deles. Veja o [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
