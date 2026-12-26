package dev.bluefalcon.engine.macos

import dev.bluefalcon.core.BlueFalconEngine
import dev.bluefalcon.core.Logger
import dev.bluefalcon.engine.apple.AppleEngine
import dev.bluefalcon.engine.apple.AppleEngineConfiguration

/**
 * macOS-specific entry point backed by the shared Apple implementation.
 */
class MacosEngine private constructor(
    apple: AppleEngine,
) : BlueFalconEngine by apple {

    constructor() : this(AppleEngine())

    /** Creates the engine with [configuration], for example with a longer operation timeout. */
    constructor(configuration: AppleEngineConfiguration, logger: Logger? = null) :
        this(AppleEngine(configuration, logger))
}
