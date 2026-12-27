package dev.bluefalcon.engine.watchos

import dev.bluefalcon.core.BlueFalconEngine
import dev.bluefalcon.core.Logger
import dev.bluefalcon.engine.apple.AppleEngine
import dev.bluefalcon.engine.apple.AppleEngineConfiguration

/**
 * watchOS-specific entry point backed by the shared Apple implementation.
 */
class WatchosEngine private constructor(
    apple: AppleEngine,
) : BlueFalconEngine by apple {

    constructor() : this(AppleEngine())

    /** Creates the engine with [configuration]. See [AppleEngineConfiguration]. */
    constructor(configuration: AppleEngineConfiguration, logger: Logger? = null) :
        this(AppleEngine(configuration, logger))
}
