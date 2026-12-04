# Haval MQTT Gateway

Aplicativo Android independente para a central do Haval. Lê propriedades veiculares por meio do serviço OEM e do Shizuku e as publica em MQTT. Não depende do Haval App Tool, não usa seus broadcasts, não publica dados de navegação ou Android Auto e não envia comandos ao veículo.

## Requirements

- Android 9 / API 28 or newer (built with compile SDK 36).
- Shizuku em execução na central e autorizado especificamente para o Haval MQTT Gateway. A disponibilidade do serviço OEM e das propriedades depende da central e do firmware.
- An MQTT broker reachable from the head unit. Configure direct WSS with `wss://host:8883/mqtt` or TLS MQTT with `ssl://host:8883`. Anonymous `tcp://` is allowed only on a trusted local network and is shown as insecure; the gateway rejects TCP when a username or password is configured.

## Setup

1. Instale `mqtt-gateway-debug.apk` na central e inicie o Shizuku.
2. Abra **Haval MQTT Gateway**, selecione **Autorizar acesso veicular via Shizuku** e conceda a permissão.
3. Configure a URI do broker, usuário/senha opcionais e prefixo dos tópicos. Use TLS e credenciais específicas. A ACL precisa permitir a publicação de telemetria e, se o Discovery estiver ativado, a publicação de configurações retidas em `homeassistant/` e a assinatura de `homeassistant/status`; a senha é protegida pelo Android Keystore.
4. Se desejado, marque **Publicar no Home Assistant** para criar automaticamente um dispositivo MQTT e sensores para os valores observados. Ative a inicialização automática apenas se desejado e selecione **Salvar e iniciar gateway**.
5. Confira o estado na tela ou notificação. O serviço veicular OEM deve estar disponível para o Shizuku.

### Conexão direta e migração

Para o broker informado, configure `wss://mosquitto.morohome.eu.org:8883/mqtt`: a conexão é direta, com subprotocolo WebSocket `mqtt`, validação da cadeia TLS e do nome do servidor. Não é necessário túnel. As opções existentes `ssl://` e `tcp://` continuam disponíveis.

Se a antiga opção de túnel estava ativada, o gateway não inicia automaticamente após a atualização: revise a URI e salve para iniciar. A URI, usuário, senha, prefixo e demais preferências são preservados; a antiga flag de túnel é removida ao salvar.

Na reconfiguração, a propriedade do cliente antigo é mantida até o Paho confirmar o encerramento antes de criar outro com o mesmo ID/persistência. Se a tentativa estiver aguardando o broker/CONNACK, a nova configuração pode esperar pela falha ou pela conclusão da tentativa; se o Paho não confirmar o encerramento, o gateway permanece bloqueado e não cria uma segunda instância até o processo encerrar.

O prefixo padrão é `gwm`. O gateway aguarda um VIN válido e publica em `<prefixo>/haval/<VIN>/<chave>`. O prefixo antigo padrão `haval/telemetry` é migrado para `gwm`; outros prefixos existentes são preservados. A alteração dos tópicos exige atualizar consumidores antigos.

Example topics:

```text
gwm/haval/<VIN>/car.basic.vehicle_speed
my-prefix/haval/<VIN>/car.basic.vehicle_speed
my-prefix/haval/<VIN>/car.gps.location
my-prefix/haval/<VIN>/car.gps.location/attributes
```

A localização vem do provedor GPS do Android/central, mediante permissão concedida pelo usuário. A telemetria usa a chave `car.gps.location`; para o Home Assistant, o gateway publica os atributos reais diretamente como JSON no tópico `<prefixo>/haval/<VIN>/car.gps.location/attributes`, sem envelope ou template. Inclui latitude, longitude, tipo de tracking/origem e precisão em metros quando disponível. Atualiza no máximo a cada 10 s ou 10 m conforme o provedor. A publicação depende de VIN válido e não contém endereço/geocodificação.

Os payloads de telemetria são JSON com `schema_version`, `vehicle_id` (prefixo completo incluindo VIN), horário UTC da observação, sequência, `app_api_version: 0`, chave, valor bruto em texto, `source` e `source_trust`. Telemetria usa QoS 1 e não é retida. O app não assina tópicos de comando MQTT.

Com a opção do Home Assistant, mensagens de configuração MQTT Discovery são publicadas sob `homeassistant/` com QoS 1 e retenção; sensores usam seus tópicos de telemetria, e o `device_tracker` GPS recebe valores JSON diretos em `car.gps.location/attributes`. O gateway assina apenas `homeassistant/status` para reagir ao reinício do HA; não assina tópicos de comando. O Home Assistant precisa estar conectado ao mesmo broker, com MQTT Discovery habilitado. Desmarcar a opção interrompe novas publicações de Discovery, mas mantém as configurações retidas e entidades existentes; uma publicação já entregue ao cliente MQTT não pode ser cancelada. Os nomes e ícones são apresentados em português; algumas classes, unidades e estados são inferidos das chaves e podem variar conforme o firmware. Valores de significado desconhecido permanecem sensores genéricos; `haval.power.ice` é inferido, não uma leitura de ignição. Como os estados não são retidos, o gateway republica observações em cache após o Discovery e a cada 60 segundos enquanto a fonte estiver conectada. Essas mensagens têm `cached: true` e mantêm o horário original; não garantem leitura nova.

As novas configurações usam `homeassistant/<domínio>/<VIN-literal>/key_<chave-em-hex>/config`. Os `unique_id` e identificadores de dispositivo permanecem estáveis. Na mudança do GPS para `car.gps.location`, o objeto Discovery mantém a identidade antiga para atualizar a entidade existente `Localização GPS` em vez de criar outra; o tópico de atributos passa a `<prefixo>/haval/<VIN>/car.gps.location/attributes`. O app não apaga nem reescreve outros tópicos antigos `vin_<VIN-em-hex>` e não executa conversão automática `sensor` → `binary_sensor`. Em outras migrações, o novo tópico pode coexistir com o antigo e disputar a mesma identidade; mantenha gateway e Discovery desligados até concluir o plano supervisionado.

**Migração das configurações antigas — não executada automaticamente:**

1. Com gateway e outros publicadores desligados, faça backup restaurável do HA (incluindo registro de entidades/dispositivos, histórico e automações) e exporte cada tópico MQTT Discovery retido com payload exato, domínio, QoS e retenção. Proteja o backup: contém VIN e dados privados.
2. Inventarie também tópicos literais já existentes e compare domínio, `unique_id`, identificador de dispositivo e `state_topic`. Separe qualquer caso de conflito, payload inesperado ou mudança de domínio `sensor` → `binary_sensor`; não os migre em lote. Mudança de domínio pode criar outra entidade e afetar IDs, histórico e automações, mesmo com o mesmo `unique_id`.
3. Reproduza a versão/configuração real de HA e broker numa cópia isolada restaurada do backup; teste remoção do tópico antigo e publicação do novo, um item por vez, e confira `entity_id`, dispositivo, histórico, personalizações e automações. Os testes isolados anteriores não estabeleceram segurança com HA offline. Se houver conflito, falha de ACL, perda de identidade ou resultado ambíguo, pare e restaure a cópia antes de prosseguir.
4. Somente após autorização explícita para alterar as retenções de produção e validação do procedimento/rollback, execute a migração supervisionada, mantendo publicadores desligados, por item e com conferência direta do broker e HA após cada etapa. Em MQTT, a remoção de um tópico retido é um PUBLISH com payload vazio e RETAIN; é destrutiva. Não a execute agora. PUBACK não comprova que a ACL permitiu a alteração nem que HA a processou; confirme por nova leitura do broker e do registro do HA. Não assuma que operações durante HA offline serão processadas.
5. Somente após validar todas as entidades e resolver mudanças de domínio, reative Discovery e verifique que não há conflitos nem tópicos antigos reaparecendo. Se necessário, pare os publicadores e restaure o backup correspondente seguindo o procedimento validado na cópia; não improvise rollback em produção.

## Data/privacy limits

- Os dados publicados podem incluir VIN e informações de ocupantes. Proteja o broker com TLS e ACLs restritivas; o prefixo também é copiado para `vehicle_id`. TCP anônimo expõe os dados na rede.
- A seleção de propriedades publicadas pode ser configurada nas opções do app por chave: intervalo zero publica mudanças de valor; um intervalo positivo limita publicações periódicas usando a observação mais recente; propriedades desmarcadas não são publicadas. As configurações aplicam-se também a GPS e valores derivados. Uma propriedade catalogada não garante que exista, seja legível ou produza valores no seu veículo. A compatibilidade de Shizuku, serviço OEM e firmware precisa ser testada na central.
- Não publica `app.*`, navegação, Android Auto, telefone, dados de SIM ou rede. `haval.power.ice` e `haval.power.flow` são inferências, não medições. O fluxo requer RPM, carregamento e um estado OEM reconhecido; para estados desconhecidos não é inventado um valor. Não reproduz a inferência AWD do Haval App Tool e precisa de validação no veículo.
- A leitura usa Binder do serviço OEM via Shizuku e não executa operações de comando. Não use a telemetria para decisões críticas de segurança.
- Sem rede, o gateway mantém o último valor por chave em memória, limitado a 2.048 chaves e aproximadamente 1 MiB. Ao reconectar ao MQTT, republica as últimas observações com seus horários originais; elas podem estar desatualizadas. Não é armazenamento durável de histórico.

## Build and tests

```sh
./gradlew :mqtt-gateway:testDebugUnitTest
./gradlew :mqtt-gateway:assembleDebug
```

The debug APK is produced at `mqtt-gateway/build/outputs/apk/debug/mqtt-gateway-debug.apk`.
