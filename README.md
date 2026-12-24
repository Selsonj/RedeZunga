# Rede Zunga

Rede mesh offline-first para mensagens de texto entre telemóveis Android próximos,
sem internet nem servidores centrais. A v1 usa **Bluetooth Low Energy** (anúncio/scan
para descoberta + GATT para dados, sem emparelhamento), **multi-hop com TTL**,
**store-and-forward**, **ACK fim-a-fim** e **E2EE** nas conversas diretas.

## Âmbito da v1

- Android-only (minSdk 24, targetSdk 36).
- Mensagens diretas 1:1 com cifra ponta-a-ponta e confirmação de entrega.
- Canais de grupo **públicos** (assinados, sem cifra E2E), propagados por flooding.
- Identidade persistente (node ID, perfil e chaves EC P-256) guardada localmente.
- Serviço em primeiro plano para manter a mesh ativa com a UI em segundo plano.
- Notificações locais Android (sem internet/push) quando chega uma mensagem com a
  app em segundo plano; banner interno e contadores de não lidas com a app aberta.
- Wi-Fi Direct, chamadas de voz, áudio e ficheiros ficam para versões seguintes.

## Arquitectura

| Camada | Ficheiros |
|---|---|
| UI Compose | `app/src/main/java/com/example/MainActivity.kt` |
| ViewModel | `app/src/main/java/com/example/ui/ZungaViewModel.kt` |
| Runtime da aplicação | `app/src/main/java/com/example/ZungaApplication.kt`, `.../runtime/ZungaRuntime.kt` |
| Motor da mesh | `app/src/main/java/com/example/network/ZungaMeshEngine.kt` |
| Transporte Bluetooth | `app/src/main/java/com/example/network/transport/BluetoothMeshTransport.kt` |
| Protocolo/codec | `app/src/main/java/com/example/protocol/MeshPacket.kt`, `PacketDeduplicator.kt` |
| Criptografia/identidade | `app/src/main/java/com/example/security/MeshCrypto.kt`, `IdentityStore.kt`, `PeerKeyStore.kt` |
| Persistência | `app/src/main/java/com/example/data/database/...` (Room) |
| Serviço em primeiro plano | `app/src/main/java/com/example/service/MeshForegroundService.kt` |

Fluxo de envio: UI → ViewModel → `ZungaRepository.sendChatMessage()` →
`ZungaMeshEngine.enqueueMessage()` → Room (status `PENDING`) →
`dispatchMessage()` → cifra/assina → `BluetoothMeshTransport.sendToAll()`.

Fluxo de recepção: GATT → `BluetoothMeshTransport` → `ZungaMeshEngine` valida
assinatura/TOFU, deduplica, entrega localmente (decifra E2EE) e responde com ACK;
pacotes para outros nós são reencaminhados com TTL decrementado e guardados em
cache de relay temporário.

## Protocolo v1

- Envelope JSON versionado (`v = 1`) com campos imutáveis assinados
  (ECDSA P-256 / SHA-256) e campos de routing mutáveis (`ttl`, `hopCount`,
  `routePath`, `visitedNodes`).
- Dados diretos: ECDH P-256 efémero por mensagem → HKDF-SHA256 → AES-256-GCM.
- Chaves públicas dos vizinhos fixadas no primeiro contacto (TOFU); uma mudança
  de chave é rejeitada.
- `ttl` inicial 5; deduplicação limitada (2048 IDs, 15 minutos).
- Transporte BLE GATT: cada nó corre servidor GATT (periférico) e cliente GATT
  (central). O cliente escreve fragmentos na característica do peer e o servidor
  responde por notificações; o MTU é pedido a 512 bytes e o framing usa linhas
  JSON terminadas em `\n`.
- Pacotes `PRESENCE` assinados distribuem chaves públicas pelos vizinhos, para
  que um remetente consiga cifrar para destinos multi-hop que ainda não ligou
  directamente; as mensagens ficam pendentes até a chave do destino chegar.
- Os pacotes `PRESENCE` também anunciam o modelo e a localização do nó. Nós a
  2 ou mais saltos aparecem na aba **Vizinhos** como "via repetidor" e podem
  ser seleccionados para iniciar uma conversa directa cifrada sem contacto
  directo prévio (a entrada expira após ~2 minutos sem presença).
- ACK explícito para mensagens diretas; mensagens pendentes são retentadas a
  cada ~10 s enquanto a mesh estiver ativa e o destinatário for conhecido.
- Notificações: com a app aberta, aparece um banner interno (6 s) e o contador de
  não lidas actualiza; a tocar abre a conversa. Em segundo plano, o serviço em
  primeiro plano emite uma notificação local Android (canal "Mensagens") que
  também abre a conversa ao tocar. Não há push/FCM nem servidor.
- Scan BLE com janelas de 10 s ligado / 15 s em pausa para reduzir bateria.
- O anúncio BLE usa um UUID de serviço 128-bit próprio
  (`4be2a1e4-da4e-43cc-8052-036c1876c88d`) em vez de UUIDs atribuídos à Google,
  evitando que os serviços Nearby/Fast Pair do Android iniciem emparelhamentos
  indesejados; o scan só aceita dispositivos que anunciem esse UUID.
- O onboarding é guardado: depois de concluído, a app abre directamente no painel.

## Build e testes

```powershell
cd C:\Users\user1\StudioProjects\RedeZunga
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:testDebugUnitTest
```

Os testes JVM/Robolectric cobrem o codec do envelope, deduplicação, criptografia
e persistência de identidade. **A vibração Bluetooth real precisa de pelo menos
três telemóveis Android** para validar A↔B↔C, entrega com destinatário offline e
background.

## Limitações conhecidas

- O Android pode suspender ou matar o processo (Doze, poupança de bateria e
  políticas de fabricante); o serviço em primeiro plano reduz mas não elimina
  esse risco.
- As notificações locais só são emitidas enquanto o processo/serviço está vivo;
  sem o processo em execução não existe push para acordar a app.
- O scan BLE usa um duty cycle fixo (10 s/15 s); poupança de bateria mais fina
  conforme utilização ainda pode ser adicionada.
- Wi-Fi Direct e chamadas de voz estão fora da v1.
- O flooding com TTL é adequado para redes pequenas (dezenas de nós); escala
  maior exige routing hierárquico.
- Backups Android estão desactivados para proteger o histórico local.
