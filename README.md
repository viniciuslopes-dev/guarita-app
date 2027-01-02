# Guarita

App Android sem anúncios para câmeras de segurança da família iCSee/XMeye, com reconhecimento de pessoas no próprio celular.

![Quatro telas do Guarita: ao vivo, gravações com pessoas, gravações com animais e desenho das áreas de passagem e invasão](docs/telas.png)

> *Ad-free Android client for iCSee/XMeye PTZ cameras. It tells people from animals on the device, realigns the camera when it loses its position, and backs up clips with people to the owner's Google Drive. Docs and UI are in Brazilian Portuguese.*

Nasceu da vontade de usar a câmera de casa em um app sem anúncios. Foi desenvolvido com o [Claude Code](https://claude.com/claude-code), testando cada etapa em uma câmera de verdade.

## O que faz

- **Ao vivo** em qualidade leve ou HD, com áudio, fala pela câmera e movimento
- **Aviso quando aparece uma pessoa.** Um modelo de IA confere as fotos no celular antes de tocar, para cachorro não virar alarme
- **Gravações** separadas em Pessoas, Animais e Tudo, com foto de cada cena, velocidade de ¼x a 4x e tela cheia. Tudo mostra o dia por hora, com imagem; cada hora se abre em intervalos de 5 minutos, que mostram o horário de cada movimento e abrem o vídeo nele. Quando a câmera já apagou a foto de uma cena, a IA confere o próprio vídeo
- **Áreas de passagem e de invasão**, que continuam no lugar quando a câmera gira
- **Posição principal que se corrige sozinha** quando o motor da câmera perde a conta dos passos
- **Cópia no Google Drive** só das cenas com pessoa, com limite de espaço e limpeza automática
- **Luz à noite**, por uma cena do app NovaDigital

## Como funciona

```mermaid
flowchart LR
  C[Câmera] -->|Wi-Fi ou P2P| G[Guarita no celular]
  G --> V[IA no aparelho: pessoa ou animal]
  V --> A[Aviso]
  V --> D[Google Drive do dono]
```

O app não tem servidor próprio. Em casa, fala direto com a câmera pela rede local. De longe, usa o serviço de encontro do fabricante, do qual depende.

| Pasta | Conteúdo |
|---|---|
| `core/` | Protocolo da câmera, posições, áreas e Drive, em Kotlin puro. Os testes usam uma câmera e um Drive simulados |
| `app/` | O aplicativo, em Jetpack Compose |

### Decisões que valem a leitura

- **Pessoa ou cachorro?** ([`Vision.kt`](app/src/main/kotlin/guarita/app/Vision.kt)) Em 736 fotos reais, trocar o D-FINE S pelo M baixou os avisos errados de 62 para 10. As pessoas perdidas foram de 11 para 10.
- **Para onde a câmera está virada?** ([`Angle.kt`](app/src/main/kotlin/guarita/app/Angle.kt)) Ela não informa o ângulo. O app compara a foto com uma de base (SIFT, do OpenCV) para levar as áreas ao lugar certo.
- **Posição que escorrega** ([`Realign.kt`](core/src/main/kotlin/guarita/core/Realign.kt)) A câmera guarda passos do motor, não imagem. O app compara com a foto de referência e corrige com toques curtos.
- **O que guardar** ([`Drive.kt`](core/src/main/kotlin/guarita/core/Drive.kt)) Cada vídeo vai da chegada à saída, junta cenas próximas e só apaga o antigo depois que o novo subiu.

## Compilar

Precisa do JDK 17 ou mais novo e do Android SDK 36. O app roda no Android 8 ou mais novo, em aparelhos de 64 bits (arm64).

```bash
./gradlew :core:test
./gradlew :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

Para gerar um release assinado, crie `assinatura.properties` na raiz, que o git ignora, com `arquivo=sua-chave.jks` e `senha=...`. O apelido da chave precisa ser `guarita`.

### Google Drive (opcional)

O Google só libera o acesso a apps cadastrados, então cada pessoa que compilar precisa do próprio cadastro:

1. Crie um projeto no Google Cloud e ative a Google Drive API.
2. Configure a tela de consentimento e inclua a sua conta como usuário de teste.
3. Crie um cliente OAuth do tipo Android com o pacote `br.pessoal.guarita` e o SHA-1 da sua chave.

O app pede só a permissão `drive.file`: enxerga os arquivos que ele mesmo criou e nada mais. Em modo de teste, o Google pode pedir a autorização de novo a cada 7 dias.

## Limites

- Testado em **uma** câmera e **um** celular. Outros modelos da mesma família podem se comportar de outro jeito.
- A IA erra. Não use como único meio de segurança.
- O protocolo não é documentado pelo fabricante, que pode mudá-lo a qualquer momento.

## Uso responsável

Use só em câmeras suas ou com autorização do dono. Defina uma senha forte na câmera: há modelos que aceitam entrar sem senha. Ao filmar áreas comuns ou a rua, respeite a privacidade dos outros.

Projeto independente, sem ligação com os fabricantes citados e sem código dos aplicativos deles.

## Licença

[MIT](LICENSE). O modelo de IA, as bibliotecas e os projetos consultados estão em [AVISOS.md](AVISOS.md).
