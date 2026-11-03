package dexagg.testsupport.fakerpc

/** How the WebSocket stream behaves (architecture.md 4.4). Apart from [FakeRpcMode]. */
enum class StreamMode {
    /** Normal. */
    UP,

    /** Connections stay open; no message at all is sent. */
    SILENT,

    /** Slot messages are sent; account messages are dropped (lost changes). */
    DROP,

    /** Every open connection is closed, and new connections are refused. */
    CLOSED,
}
