# mondonode-plugin-icmp — Architecture

```mermaid
classDiagram
    %% ─── Android / OS boundary ───────────────────────────────────────────────
    class Service {
        <<Android>>
        +onBind(intent Intent) IBinder
        +onCreate()
        +onDestroy()
    }

    %% ─── SDK base ─────────────────────────────────────────────────────────────
    class PluginServiceBase {
        <<abstract, SDK>>
        #hostBridge IPluginHostBridge?
        -keyAlias String
        -keyPair KeyPair?
        +onBind(intent Intent) IBinder
        +onGetManifest() PluginManifest*
        +onSubscribe(callback IDataCallback)*
        +onUnsubscribe()*
        +onConfigure(configJson String) Boolean*
        +onExecute(configJson String, callback IDataCallback)*
        -generateOrLoadKeyPair()
        -signNonce(nonce ByteArray) String
    }

    %% ─── ICMP Plugin ──────────────────────────────────────────────────────────
    class IcmpPluginService {
        <<Service APK>>
        -scope CoroutineScope
        -streamJob Job?
        -configuredMonitors List~MonitorDefinition~$volatile
        +PLUGIN_ID$ String = "com.systemhalted.mondonode.plugin.icmp"
        +CAPABILITY_ID$ String = "icmp_ping"
        -DEFAULT_COUNT$ Int = 3
        -DEFAULT_TIMEOUT_SECONDS$ Int = 5
        +onGetManifest() PluginManifest
        +onSubscribe(callback IDataCallback)
        +onUnsubscribe()
        +onConfigure(configJson String) Boolean
        +onExecute(configJson String, callback IDataCallback)
        -runPing(host String, count Int, timeoutSeconds Int) MetricData
        -tryExecPing(host String, count Int, timeoutSeconds Int) Map~String,String~?
        -parsePingOutput(host String, output String, sentCount Int) Map~String,String~?
        -fallbackIsReachable(host String, count Int, timeoutSeconds Int) Map~String,String~
    }

    %% ─── AIDL interfaces ──────────────────────────────────────────────────────
    class IMondoPlugin {
        <<AIDL interface>>
        +authenticate(nonce ByteArray) String
        +getPublicKey() String
        +getManifest() String
        +subscribe(callback IDataCallback)
        +unsubscribe()
        +configure(configJson String) Boolean
        +execute(configJson String, callback IDataCallback)
        +setHostBridge(bridge IPluginHostBridge)
    }

    class IDataCallback {
        <<AIDL oneway>>
        +onMetricReceived(metricJson String)
        +onPluginError(code String, message String)
        +onPluginStatusChanged(status String)
    }

    class IPluginHostBridge {
        <<AIDL interface>>
        +isDependencyAvailable(pluginId String) Boolean
        +requestExecute(pluginId String, configJson String, callback IPluginDependencyCallback)
    }

    class IPluginDependencyCallback {
        <<AIDL oneway>>
        +onResult(sourcePluginId String, metricJson String)
        +onError(sourcePluginId String, errorCode String, message String)
    }

    %% ─── SDK data models ──────────────────────────────────────────────────────
    class MetricData {
        <<Serializable, SDK>>
        +pluginId String
        +capabilityId String
        +timestampMs Long
        +values Map~String,String~
        +monitorId String?
    }

    class MonitorDefinition {
        <<Serializable, SDK>>
        +id String
        +name String
        +pluginId String
        +enabled Boolean
        +schedulingMode SchedulingMode
        +intervalSeconds Int
        +parameters Map~String,String~
        +pipeline List~PipelineStep~
    }

    class PluginManifest {
        <<Serializable, SDK>>
        +pluginId String
        +name String
        +version String
        +author String
        +description String
        +capabilities List~PluginCapability~
        +publicKeyBase64 String
        +pluginDependencies List~PluginDependency~
    }

    class PluginCapability {
        <<Serializable, SDK>>
        +type PluginCapabilityType
        +id String
        +name String
        +description String
        +parameters List~PluginParameterSpec~
        +inputQueueMode InputQueueMode
    }

    class PluginParameterSpec {
        <<Serializable, SDK>>
        +key String
        +type ParamType
        +shortName String
        +description String
        +required Boolean
        +unit String?
        +validRange ValidRange?
        +acceptableValues List~String~?
        +defaultValue String?
    }

    class ValidRange {
        <<Serializable, SDK>>
        +min Double
        +max Double
    }

    class PluginDependency {
        <<Serializable, SDK>>
        +pluginId String
        +name String
        +required Boolean
        +reason String
    }

    %% ─── Enumerations ─────────────────────────────────────────────────────────
    class PluginCapabilityType {
        <<enum, SDK>>
        NETWORK_MONITOR
        SYSTEM_MONITOR
        ANALYZER
        REPORTER
        CUSTOM
    }

    class ParamType {
        <<enum, SDK>>
        STRING
        INT
        FLOAT
        BOOLEAN
        ENUM
    }

    class InputQueueMode {
        <<enum, SDK>>
        QUEUED
        UNQUEUED
        USER_CHOICE
    }

    class SchedulingMode {
        <<enum, SDK>>
        EXACT
        INEXACT
        NONE
    }

    %% ─── Metric value keys produced by IcmpPluginService ─────────────────────
    class IcmpMetricValues {
        <<output shape — values map>>
        host String
        ping_attempted String
        ping_sent String
        ping_received String
        rtt_min_ms String
        rtt_avg_ms String
        rtt_max_ms String
        packet_loss_percent String
        reachable String
        method String = "exec" | "isReachable" | "exec_fallback"
        error String?
    }

    %% ─── Manifest description (ICMP capability wiring) ───────────────────────
    class IcmpCapability {
        <<runtime config shape>>
        type = NETWORK_MONITOR
        id = "icmp_ping"
        name = "ICMP Ping"
        param: host STRING required
        param: count INT optional default=3 range 1-20
        param: timeout_seconds INT optional default=5 range 1-60
    }

    %% ─── Relationships ────────────────────────────────────────────────────────

    Service <|-- PluginServiceBase : extends
    PluginServiceBase <|-- IcmpPluginService : extends
    PluginServiceBase ..|> IMondoPlugin : implements (inner Stub)

    IcmpPluginService ..> IDataCallback : calls (onMetricReceived / onPluginError)
    IcmpPluginService ..> IPluginHostBridge : holds ref (unused in ICMP)
    IPluginHostBridge ..> IPluginDependencyCallback : returns result via

    IcmpPluginService ..> MetricData : creates & serializes
    IcmpPluginService ..> MonitorDefinition : deserializes from configJson
    IcmpPluginService ..> PluginManifest : constructs in onGetManifest()

    PluginManifest "1" *-- "1..*" PluginCapability : capabilities
    PluginManifest "1" *-- "0..*" PluginDependency : pluginDependencies
    PluginCapability "1" *-- "0..*" PluginParameterSpec : parameters
    PluginParameterSpec "1" o-- "0..1" ValidRange : validRange

    PluginCapability --> PluginCapabilityType : type
    PluginCapability --> InputQueueMode : inputQueueMode
    PluginParameterSpec --> ParamType : type
    MonitorDefinition --> SchedulingMode : schedulingMode

    IcmpPluginService ..> IcmpMetricValues : produces (values map keys)
    IcmpPluginService ..> IcmpCapability : declared in manifest
```
