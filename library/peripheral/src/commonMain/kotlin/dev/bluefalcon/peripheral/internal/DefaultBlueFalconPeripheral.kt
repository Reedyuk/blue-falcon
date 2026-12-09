package dev.bluefalcon.peripheral.internal

import dev.bluefalcon.core.L2capException
import dev.bluefalcon.peripheral.BlueFalconPeripheral
import dev.bluefalcon.peripheral.GattCharacteristicReadRequest
import dev.bluefalcon.peripheral.GattCharacteristicWrite
import dev.bluefalcon.peripheral.GattCharacteristicWriteBatchRequest
import dev.bluefalcon.peripheral.GattCharacteristicWriteRequest
import dev.bluefalcon.peripheral.GattCharacteristicId
import dev.bluefalcon.peripheral.GattDescriptorReadRequest
import dev.bluefalcon.peripheral.GattDescriptorWriteRequest
import dev.bluefalcon.peripheral.GattExecuteWriteRequest
import dev.bluefalcon.peripheral.GattResponseStatus
import dev.bluefalcon.peripheral.GattServerRequest
import dev.bluefalcon.peripheral.L2capListener
import dev.bluefalcon.peripheral.NotificationReadiness
import dev.bluefalcon.peripheral.NotificationReadinessState
import dev.bluefalcon.peripheral.PeripheralCapabilities
import dev.bluefalcon.peripheral.PeripheralConfig
import dev.bluefalcon.peripheral.PeripheralEvent
import dev.bluefalcon.peripheral.PeripheralLifecycleException
import dev.bluefalcon.peripheral.PeripheralManagerState
import dev.bluefalcon.peripheral.PeripheralSession
import dev.bluefalcon.peripheral.PeripheralSessionId
import dev.bluefalcon.peripheral.copyForBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

internal class DefaultBlueFalconPeripheral(
    private val backend: PeripheralBackend,
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
    requestCapacity: Int = DefaultBufferCapacity,
    eventCapacity: Int = DefaultBufferCapacity,
    backendEventCapacity: Int = DefaultBackendEventCapacity,
) : BlueFalconPeripheral {

    init {
        require(requestCapacity > 0) { "Request capacity must be positive" }
        require(eventCapacity > 0) { "Event capacity must be positive" }
        require(backendEventCapacity > 0) { "Backend event capacity must be positive" }
    }

    private val lifecycleMutex = Mutex()
    private val sessionMutex = Mutex()
    private val pendingResponseMutex = Mutex()
    private val requestAdmission = PeripheralRequestAdmission()
    private var currentBackendSink: BackendEventSink? = null
    private val managerJob = SupervisorJob()
    private val managerScope = CoroutineScope(
        coroutineContext.minusKey(Job) + managerJob,
    )
    private val pluginRegistry = DefaultPeripheralPluginRegistry(this, managerScope.coroutineContext)
    private val sessionRegistry = mutableMapOf<PeripheralSessionId, DefaultPeripheralSession>()
    private val pendingResponses =
        mutableMapOf<PeripheralSessionId, MutableSet<DefaultGattResponseHandle>>()
    private val inactivityJobs = mutableMapOf<PeripheralSessionId, PeripheralInactivityWatchdog>()
    private val inactivityAdmission = PeripheralRequestAdmission(maximumBytes = 0)
    private val inactivityTokens = mutableMapOf<PeripheralSessionId, Long>()
    private var nextGeneration = 0L
    private var nextInactivityToken = 0L
    private var nextSessionReadinessEpoch = 0L
    private val mutableActiveGeneration = MutableStateFlow(NoGeneration)
    private var activeGeneration: Long
        get() = mutableActiveGeneration.value
        set(value) { mutableActiveGeneration.value = value }
    private var activeConfig: PeripheralConfig? = null
    private val l2capListeners = MutableStateFlow<Set<DefaultL2capListener>>(emptySet())
    private var closeStarted = false
    private val closeCompletion = CompletableDeferred<Throwable?>()
    private val readinessCloseCompletion = CompletableDeferred<Throwable?>()

    private val mutableState = MutableStateFlow<PeripheralManagerState>(
        PeripheralManagerState.Stopped,
    )
    override val state: StateFlow<PeripheralManagerState> = mutableState.asStateFlow()

    override val capabilities: PeripheralCapabilities = backend.capabilities

    override val plugins = pluginRegistry

    private val mutableSessions = MutableStateFlow<Set<PeripheralSession>>(emptySet())
    override val sessions: StateFlow<Set<PeripheralSession>> = mutableSessions.asStateFlow()

    private val requestChannel = Channel<AdmittedPublicRequest>(requestCapacity)
    override val requests: Flow<GattServerRequest> = flow {
        for (admitted in requestChannel) {
            admitted.permit.delivered()
            if (admitted.token.isCurrent()) emit(admitted.request)
        }
    }

    private val requestIngressChannel = Channel<RegisteredBackendRequest>(requestCapacity)
    private val requestIngressProcessor = managerScope.launch(start = CoroutineStart.UNDISPATCHED) {
        for (registeredRequest in requestIngressChannel) {
            try {
                processRegisteredRequest(registeredRequest)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                registeredRequest.deadlineJob?.cancel()
                registeredRequest.responseHandle?.expire(GattResponseStatus.UnlikelyError)
                if (registeredRequest.generation == activeGeneration && registeredRequest.token.isCurrent()) {
                    eventChannel.trySend(PeripheralEvent.PlatformFailure(cause))
                }
            } finally {
                if (!registeredRequest.publicQueued) registeredRequest.permit.delivered()
            }
        }
    }

    private val eventChannel = Channel<PeripheralEvent>(eventCapacity)
    override val events: Flow<PeripheralEvent> = eventChannel.receiveAsFlow()

    private val mutableNotificationReadiness = MutableSharedFlow<NotificationReadiness>(
        extraBufferCapacity = eventCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val mutableNotificationReadinessState =
        MutableStateFlow(NotificationReadinessState())
    override val notificationReadinessState: StateFlow<NotificationReadinessState> =
        mutableNotificationReadinessState.asStateFlow()
    override val notificationReadiness: Flow<NotificationReadiness> = channelFlow {
        val forwarding = launch(start = CoroutineStart.UNDISPATCHED) {
            mutableNotificationReadiness.collect { send(it) }
        }
        val failure = readinessCloseCompletion.await()
        forwarding.cancelAndJoin()
        failure?.let { throw it }
    }

    // Native callbacks cannot suspend. Keep at most capacity queued events plus
    // one in-flight event. Losing state/lifecycle events is terminal for this run.
    private val backendEventChannel = Channel<BackendEvent>(backendEventCapacity)
    private val backendEventOverflow = MutableStateFlow<BackendEventOverflow?>(null)
    // A fixed, conflated monitor also wakes when the consumer drains the queue
    // between trySend failing and the overflow flag being published. Never launch
    // a new coroutine for each rejected callback.
    private val backendEventOverflowProcessor = managerScope.launch(start = CoroutineStart.UNDISPATCHED) {
        backendEventOverflow.filterNotNull().collect { overflow ->
            try {
                failBackendEventOverflow(overflow)
            } finally {
                backendEventOverflow.compareAndSet(overflow, null)
            }
        }
    }
    private val backendEventProcessor = managerScope.launch(start = CoroutineStart.UNDISPATCHED) {
        for (event in backendEventChannel) {
            try {
                processBackendEvent(event)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                eventChannel.trySend(PeripheralEvent.PlatformFailure(cause))
            }
        }
    }

    private fun submitBackendEvent(event: BackendEvent) {
        if (event.generation != activeGeneration) return
        if (backendEventOverflow.value?.generation == event.generation) return
        val result = backendEventChannel.trySend(event)
        if (result.isSuccess || result.isClosed) return
        while (event.generation == activeGeneration) {
            val current = backendEventOverflow.value
            if (current?.generation == event.generation) return
            val overflow = BackendEventOverflow(
                event.generation,
                PeripheralLifecycleException("Backend event queue capacity exceeded"),
            )
            if (backendEventOverflow.compareAndSet(current, overflow)) return
        }
    }

    private suspend fun failBackendEventOverflow(overflow: BackendEventOverflow) {
        lifecycleMutex.withLock {
            if (overflow.generation != activeGeneration) return
            withContext(NonCancellable) {
                activeGeneration = NoGeneration
                retireIngress()
                activeConfig = null
                mutableState.value = PeripheralManagerState.Stopping
                closeL2capListeners()
                val closingSessions = beginCloseAllSessions()
                try {
                    backend.stop()
                } catch (cause: Throwable) {
                    overflow.cause.addSuppressed(cause)
                } finally {
                    try {
                        finishCloseAllSessions(closingSessions)
                    } catch (cause: Throwable) {
                        overflow.cause.addSuppressed(cause)
                    }
                    // No new generation can start while lifecycleMutex is held.
                    // Free the failed run's capacity before publishing Failed.
                    while (backendEventChannel.tryReceive().isSuccess) { }
                    mutableState.value = PeripheralManagerState.Failed(overflow.cause)
                    eventChannel.trySend(PeripheralEvent.PlatformFailure(overflow.cause))
                }
            }
        }
    }

    override suspend fun start(config: PeripheralConfig) {
        val backendConfig = config.copyForBackend()
        lifecycleMutex.withLock {
            val current = mutableState.value
            if (closeStarted || current != PeripheralManagerState.Stopped) {
                throw PeripheralLifecycleException(
                    "Peripheral can only start from Stopped; current state is $current",
                )
            }

            val generation = ++nextGeneration
            activeGeneration = generation
            activeConfig = backendConfig
            mutableState.value = PeripheralManagerState.Starting
            try {
                backend.start(
                    backendConfig,
                    BackendEventSink(generation, backendConfig.responseDeadline).also { currentBackendSink = it },
                )
                mutableState.value = PeripheralManagerState.Running
            } catch (cause: Throwable) {
                withContext(NonCancellable) {
                    val closingSessions = beginCloseAllSessions()
                    try {
                        backend.stop()
                    } catch (rollbackFailure: Throwable) {
                        cause.addSuppressed(rollbackFailure)
                    }
                    finishCloseAllSessions(closingSessions)
                    activeGeneration = NoGeneration
                    retireIngress()
                    activeConfig = null
                    mutableState.value = PeripheralManagerState.Failed(cause)
                }
                throw cause
            }
        }
    }

    override suspend fun stop() {
        lifecycleMutex.withLock {
            when (mutableState.value) {
                PeripheralManagerState.Stopped,
                PeripheralManagerState.Closed,
                -> return

                else -> withContext(NonCancellable) {
                    mutableState.value = PeripheralManagerState.Stopping
                    activeGeneration = NoGeneration
                    retireIngress()
                    activeConfig = null
                    closeL2capListeners()
                    val closingSessions = beginCloseAllSessions()
                    var failure: Throwable? = null
                    try {
                        backend.stop()
                    } catch (cause: Throwable) {
                        failure = cause
                    }
                    finishCloseAllSessions(closingSessions)
                    if (failure == null) {
                        mutableState.value = PeripheralManagerState.Stopped
                    } else {
                        mutableState.value = PeripheralManagerState.Failed(failure)
                        throw failure
                    }
                }
            }
        }
    }

    override suspend fun close() = withContext(NonCancellable) {
        var failure: Throwable? = null
        val ownsClose = lifecycleMutex.withLock {
            if (closeStarted) {
                return@withLock false
            }
            closeStarted = true

            val shouldStop = mutableState.value != PeripheralManagerState.Stopped
            activeGeneration = NoGeneration
            retireIngress()
            activeConfig = null
            closeL2capListeners()
            val closingSessions = beginCloseAllSessions()

            if (shouldStop) {
                mutableState.value = PeripheralManagerState.Stopping
                try {
                    backend.stop()
                } catch (cause: Throwable) {
                    failure = cause
                }
            }

            try {
                backend.close()
            } catch (cause: Throwable) {
                if (failure == null) {
                    failure = cause
                } else {
                    failure.addSuppressed(cause)
                }
            }
            finishCloseAllSessions(closingSessions)

            backendEventChannel.close(failure)
            requestIngressChannel.close(failure)
            requestChannel.close(failure)
            eventChannel.close(failure)
            readinessCloseCompletion.complete(failure)
            true
        }

        if (!ownsClose) {
            closeCompletion.await()?.let { throw it }
            return@withContext
        }

        requestIngressProcessor.join()
        backendEventProcessor.join()
        backendEventOverflowProcessor.cancelAndJoin()
        try {
            pluginRegistry.close()
        } catch (cause: Throwable) {
            if (failure == null) {
                failure = cause
            } else {
                failure.addSuppressed(cause)
            }
        }
        managerJob.cancelAndJoin()
        lifecycleMutex.withLock {
            mutableState.value = PeripheralManagerState.Closed
        }
        closeCompletion.complete(failure)
        failure?.let { throw it }
        Unit
    }

    override suspend fun publishL2capChannel(secure: Boolean): L2capListener {
        if (!capabilities.l2capServer) {
            throw L2capException("L2CAP channel server is not supported on this platform")
        }
        return lifecycleMutex.withLock {
            val current = mutableState.value
            if (closeStarted || current != PeripheralManagerState.Running) {
                throw PeripheralLifecycleException(
                    "L2CAP channels can only be published while Running; current state is $current",
                )
            }
            if (l2capListeners.value.size >= MaximumL2capListeners) {
                throw L2capException("At most $MaximumL2capListeners L2CAP listeners can be published at once")
            }
            val listener = DefaultL2capListener(secure) { closed ->
                l2capListeners.update { it - closed }
            }
            listener.attach(backend.publishL2capChannel(secure, listener))
            l2capListeners.update { it + listener }
            // A platform failure may close the listener before it is registered.
            if (!listener.isOpen) l2capListeners.update { it - listener }
            listener
        }
    }

    /** Listeners own native servers and sockets; they close before the backend stops. */
    private fun closeL2capListeners() {
        l2capListeners.value.forEach { it.close() }
    }

    private suspend fun processBackendEvent(event: BackendEvent) {
        var readinessToPublish: NotificationReadiness? = null
        lifecycleMutex.withLock {
            if (event.generation != activeGeneration) {
                return
            }

            when (event) {
                is BackendEvent.SessionOpened -> {
                    if (!event.token.isCurrent()) return
                    if (mutableState.value != PeripheralManagerState.Running) return
                    openSession(event.sessionId, event.maximumUpdateValueLength, event.token)
                }

                is BackendEvent.SessionClosed -> {
                    if (sessionRegistry[event.sessionId]?.token === event.token) closeSession(event.sessionId, event.cause)
                }
                is BackendEvent.SubscriptionsChanged -> {
                    if (event.token?.isCurrent() != true) return
                    val session = openSession(event.sessionId, null, event.token)
                    session.updateSubscriptions(event.subscriptions)
                    refreshInactivityDeadline(event.sessionId)
                }

                is BackendEvent.MaximumUpdateValueLengthChanged -> {
                    if (event.token?.isCurrent() != true) return
                    val session = openSession(event.sessionId, null, event.token)
                    session.updateMaximumUpdateValueLength(event.maximumUpdateValueLength)
                    refreshInactivityDeadline(event.sessionId)
                }

                is BackendEvent.NotificationReady -> {
                    if (event.readiness is NotificationReadiness.Session && (event.token?.isCurrent() != true || sessionRegistry[event.readiness.sessionId]?.token !== event.token)) return
                    readinessToPublish = event.readiness
                    when (event.readiness) {
                        NotificationReadiness.Manager -> {
                            val current = mutableNotificationReadinessState.value
                            mutableNotificationReadinessState.value = current.copy(
                                managerEpoch = current.managerEpoch + 1L,
                            )
                            sessionRegistry.values.forEach {
                                it.signalNotificationReady()
                            }
                        }

                        is NotificationReadiness.Session -> {
                            if (event.readiness.sessionId in sessionRegistry) {
                                val current = mutableNotificationReadinessState.value
                                val nextEpoch = ++nextSessionReadinessEpoch
                                mutableNotificationReadinessState.value = current.copy(
                                    sessionEpochs = current.sessionEpochs +
                                        (event.readiness.sessionId to nextEpoch),
                                )
                            }
                            sessionRegistry[event.readiness.sessionId]?.signalNotificationReady()
                        }
                    }
                }

                is BackendEvent.PlatformFailure -> {
                    if (event.token != null && !event.token.isCurrent()) return
                    eventChannel.trySend(PeripheralEvent.PlatformFailure(event.cause))
                }

                is BackendEvent.InactivityExpired -> {
                    if (inactivityTokens[event.sessionId] != event.token) return
                    inactivityJobs.remove(event.sessionId)?.cancel()
                    inactivityTokens.remove(event.sessionId)
                    if (isSessionInactive(event.sessionId)) {
                        closeSession(event.sessionId, null)
                    } else {
                        refreshInactivityDeadline(event.sessionId)
                    }
                }
            }
        }
        readinessToPublish?.let { mutableNotificationReadiness.tryEmit(it) }
    }

    private suspend fun openSession(
        sessionId: PeripheralSessionId,
        maximumUpdateValueLength: Int?,
        token: BackendSessionToken = BackendSessionToken(sessionId),
    ): DefaultPeripheralSession {
        sessionRegistry[sessionId]?.takeIf { it.token !== token }?.let { closeSession(sessionId, null) }
        return sessionMutex.withLock {
            val existing = sessionRegistry[sessionId]
            if (existing != null) {
                if (maximumUpdateValueLength != null) {
                    existing.updateMaximumUpdateValueLength(maximumUpdateValueLength)
                }
                refreshInactivityDeadline(sessionId)
                return@withLock existing
            }

            val session = DefaultPeripheralSession(
                id = sessionId,
                backend = backend,
                token = token,
                parentJob = managerJob,
                maximumUpdateValueLength = maximumUpdateValueLength,
                disconnectConfirmationTimeout = activeConfig?.disconnectConfirmationTimeout
                    ?.takeIf { capabilities.connectionLifecycleVisibility },
            )
            sessionRegistry[sessionId] = session
            publishSessions()
            refreshInactivityDeadline(sessionId)
            session
        }
    }

    private suspend fun closeSession(
        sessionId: PeripheralSessionId,
        cause: Throwable?,
    ) {
        cancelInactivityDeadline(sessionId)
        expirePendingResponses(sessionId)
        val session = sessionMutex.withLock {
            sessionRegistry.remove(sessionId).also { publishSessions() }
        } ?: return

        removeSessionReadinessState(sessionId)
        currentBackendSink?.retireToken(session.token)
        try { backend.retireSession(session.token.backendToken) }
        catch (cause: Throwable) { eventChannel.trySend(PeripheralEvent.PlatformFailure(cause)) }
        session.beginClose()
        session.finishClose()
        eventChannel.trySend(PeripheralEvent.SessionClosed(sessionId, cause))
    }

    private fun retireIngress() {
        currentBackendSink?.retireAllTokens()
        currentBackendSink = null
        while (true) {
            val queued = requestIngressChannel.tryReceive().getOrNull() ?: break
            queued.deadlineJob?.cancel()
            queued.responseHandle?.tryExpire()
            queued.permit.delivered()
        }
        while (true) {
            val queued = requestChannel.tryReceive().getOrNull() ?: break
            queued.permit.delivered()
        }
    }

    private suspend fun beginCloseAllSessions(): List<DefaultPeripheralSession> {
        inactivityJobs.values.forEach { it.cancel() }
        inactivityJobs.clear()
        inactivityTokens.clear()
        expireAllPendingResponses()
        val sessions = sessionMutex.withLock {
            sessionRegistry.values.toList().also {
                sessionRegistry.clear()
                publishSessions()
            }
        }
        mutableNotificationReadinessState.value =
            mutableNotificationReadinessState.value.copy(sessionEpochs = emptyMap())
        sessions.forEach { it.beginClose() }
        return sessions
    }

    private suspend fun finishCloseAllSessions(sessions: List<DefaultPeripheralSession>) {
        sessions.forEach { it.finishClose() }
    }

    private fun publishSessions() {
        mutableSessions.value = sessionRegistry.values.toSet()
    }

    private fun removeSessionReadinessState(sessionId: PeripheralSessionId) {
        val current = mutableNotificationReadinessState.value
        if (sessionId !in current.sessionEpochs) return
        mutableNotificationReadinessState.value = current.copy(
            sessionEpochs = current.sessionEpochs - sessionId,
        )
    }

    private suspend fun processRegisteredRequest(
        registeredRequest: RegisteredBackendRequest,
    ) = lifecycleMutex.withLock {
        val request = registeredRequest.request
        if (registeredRequest.generation != activeGeneration || !registeredRequest.token.isCurrent()) {
            rejectRegisteredRequest(registeredRequest)
            return@withLock
        }

        val responseHandle = registeredRequest.responseHandle
        if (responseHandle != null && !responseHandle.isPending()) {
            return@withLock
        }

        val session = sessionRegistry[request.sessionId]?.takeIf { it.token === registeredRequest.token }
            ?: openSession(request.sessionId, null, registeredRequest.token)
        if (responseHandle != null) {
            registerPendingResponse(request.sessionId, responseHandle)
            cancelInactivityDeadline(request.sessionId)
        }

        val publicRequest = request.toPublicRequest(session, responseHandle)
        if (requestChannel.trySend(AdmittedPublicRequest(publicRequest, registeredRequest.token, registeredRequest.permit)).isFailure) {
            if (responseHandle != null) {
                registeredRequest.deadlineJob?.cancel()
                try {
                    responseHandle.expire(GattResponseStatus.UnlikelyError)
                } finally {
                    unregisterPendingResponse(request.sessionId, responseHandle)
                }
            }
            emitRequestDropped(request)
            refreshInactivityDeadline(request.sessionId)
            return@withLock
        }

        registeredRequest.publicQueued = true
        if (responseHandle == null) {
            refreshInactivityDeadline(request.sessionId)
        }
    }

    private suspend fun rejectRegisteredRequest(
        registeredRequest: RegisteredBackendRequest,
    ) {
        registeredRequest.deadlineJob?.cancel()
        registeredRequest.responseHandle?.expire(GattResponseStatus.UnlikelyError)
        if (registeredRequest.generation == activeGeneration && registeredRequest.token.isCurrent()) emitRequestDropped(registeredRequest.request)
    }

    private suspend fun registerPendingResponse(
        sessionId: PeripheralSessionId,
        responseHandle: DefaultGattResponseHandle,
    ) {
        pendingResponseMutex.withLock {
            pendingResponses.getOrPut(sessionId, ::mutableSetOf).add(responseHandle)
        }
    }

    private suspend fun unregisterPendingResponse(
        sessionId: PeripheralSessionId,
        responseHandle: DefaultGattResponseHandle,
    ) {
        pendingResponseMutex.withLock {
            val sessionResponses = pendingResponses[sessionId] ?: return@withLock
            sessionResponses.remove(responseHandle)
            if (sessionResponses.isEmpty()) pendingResponses.remove(sessionId)
        }
    }

    private fun scheduleResponseDeadline(
        sessionId: PeripheralSessionId,
        requestType: dev.bluefalcon.peripheral.GattRequestType,
        responseHandle: DefaultGattResponseHandle,
        responseDeadline: Duration,
        token: BackendSessionToken,
        generation: Long,
        permit: PeripheralRequestAdmission.Permit,
    ): Job = managerScope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            val completed = withTimeoutOrNull(responseDeadline) {
                responseHandle.awaitTerminal()
                true
            } == true

            if (!completed && generation == activeGeneration && token.isCurrent()) {
                try {
                    if (responseHandle.expire(GattResponseStatus.UnlikelyError)) {
                        eventChannel.trySend(
                            PeripheralEvent.ResponseTimedOut(sessionId, requestType),
                        )
                    }
                } catch (cause: Throwable) {
                    eventChannel.trySend(PeripheralEvent.PlatformFailure(cause))
                    eventChannel.trySend(
                        PeripheralEvent.ResponseTimedOut(sessionId, requestType),
                    )
                }
            }

            unregisterPendingResponse(sessionId, responseHandle)
            lifecycleMutex.withLock {
                if (generation == activeGeneration && token.isCurrent() && sessionRegistry[sessionId]?.token === token) refreshInactivityDeadline(sessionId)
            }
        } finally { permit.responseCompleted() }
    }

    private suspend fun refreshInactivityDeadline(sessionId: PeripheralSessionId) {
        if (capabilities.connectionLifecycleVisibility || !isSessionInactive(sessionId)) {
            cancelInactivityDeadline(sessionId)
            return
        }
        val timeout = activeConfig?.inactiveSessionTimeout ?: return
        val generation = activeGeneration
        if (generation == NoGeneration) return
        val token = ++nextInactivityToken
        inactivityTokens[sessionId] = token
        inactivityJobs[sessionId]?.takeIf { it.isActive }?.let {
            it.refresh(token)
            return
        }
        cancelInactivityDeadline(sessionId)
        val watch = PeripheralInactivityWatchdog.start(managerScope, timeout, token, inactivityAdmission) { expiredToken ->
            submitBackendEvent(BackendEvent.InactivityExpired(generation, sessionId, expiredToken))
        }
        if (watch == null) {
            backendEventOverflow.compareAndSet(null, BackendEventOverflow(generation, PeripheralLifecycleException("Peripheral inactivity watchdog capacity exceeded")))
            return
        }
        inactivityTokens[sessionId] = token
        inactivityJobs[sessionId] = watch
    }

    private suspend fun isSessionInactive(sessionId: PeripheralSessionId): Boolean {
        val session = sessionRegistry[sessionId] ?: return false
        if (session.hasActiveSubscriptions) return false
        return pendingResponseMutex.withLock {
            pendingResponses[sessionId].isNullOrEmpty()
        }
    }

    private fun cancelInactivityDeadline(sessionId: PeripheralSessionId) {
        inactivityJobs.remove(sessionId)?.cancel()
        inactivityTokens.remove(sessionId)
    }

    private suspend fun expirePendingResponses(sessionId: PeripheralSessionId) {
        val responses = pendingResponseMutex.withLock {
            pendingResponses.remove(sessionId)?.toList().orEmpty()
        }
        responses.forEach { it.expire() }
    }

    private suspend fun expireAllPendingResponses() {
        val responses = pendingResponseMutex.withLock {
            pendingResponses.values.flatten().also { pendingResponses.clear() }
        }
        responses.forEach { it.expire() }
    }

    private fun emitRequestDropped(request: BackendGattServerRequest) {
        eventChannel.trySend(
            PeripheralEvent.RequestDropped(
                sessionId = request.sessionId,
                requestType = request.requestType,
            ),
        )
    }

    private fun BackendGattServerRequest.toPublicRequest(
        session: DefaultPeripheralSession,
        responseHandle: DefaultGattResponseHandle?,
    ): GattServerRequest = when (this) {
        is BackendCharacteristicReadRequest -> GattCharacteristicReadRequest(
            session = session,
            serviceId = serviceId,
            characteristicId = characteristicId,
            offset = offset,
            response = requireNotNull(responseHandle),
        )

        is BackendCharacteristicWriteRequest -> GattCharacteristicWriteRequest(
            session = session,
            serviceId = serviceId,
            characteristicId = characteristicId,
            offset = offset,
            value = value,
            preparedWrite = preparedWrite,
            response = responseHandle,
        )

        is BackendCharacteristicWriteBatchRequest -> GattCharacteristicWriteBatchRequest(
            session = session,
            writes = writes.map { write ->
                GattCharacteristicWrite(
                    serviceId = write.serviceId,
                    characteristicId = write.characteristicId,
                    offset = write.offset,
                    value = write.value,
                )
            },
            response = requireNotNull(responseHandle),
        )
        is BackendDescriptorReadRequest -> GattDescriptorReadRequest(
            session = session,
            serviceId = serviceId,
            characteristicId = characteristicId,
            descriptorId = descriptorId,
            offset = offset,
            response = requireNotNull(responseHandle),
        )

        is BackendDescriptorWriteRequest -> GattDescriptorWriteRequest(
            session = session,
            serviceId = serviceId,
            characteristicId = characteristicId,
            descriptorId = descriptorId,
            offset = offset,
            value = value,
            preparedWrite = preparedWrite,
            response = responseHandle,
        )

        is BackendExecuteWriteRequest -> GattExecuteWriteRequest(
            session = session,
            execute = execute,
            response = requireNotNull(responseHandle),
        )
    }

    private inner class BackendEventSink(
        private val generation: Long,
        private val responseDeadline: Duration,
    ) : PeripheralBackendEventSink {
        private val tokens = MutableStateFlow<Map<PeripheralSessionId, BackendSessionToken>>(emptyMap())
        private fun removeExactToken(token: BackendSessionToken) {
            while (true) {
                val current = tokens.value
                if (current[token.sessionId] !== token) return
                if (tokens.compareAndSet(current, current - token.sessionId)) return
            }
        }
        fun retireToken(token: BackendSessionToken) {
            token.retire()
            token.backendToken.retire()
            removeExactToken(token)
        }
        fun retireAllTokens() {
            while (true) {
                val old = tokens.value
                if (tokens.compareAndSet(old, emptyMap())) {
                    old.values.forEach { it.retire(); it.backendToken.retire() }
                    return
                }
            }
        }
        private fun failPeerAdmission() {
            val failure = BackendEventOverflow(generation, PeripheralLifecycleException("Peripheral peer owner capacity exceeded"))
            if (generation == activeGeneration) backendEventOverflow.compareAndSet(null, failure)
        }
        private fun wrap(source: BackendSessionToken): BackendSessionToken {
            lateinit var wrapped: BackendSessionToken
            wrapped = BackendSessionToken(source.sessionId, original = source.backendToken) {
                generation == activeGeneration && tokens.value[source.sessionId] === wrapped && source.isCurrent()
            }
            return wrapped
        }
        private fun tokenFor(id: PeripheralSessionId): BackendSessionToken {
            while (true) {
                if (generation != activeGeneration || backendEventOverflow.value?.generation == generation) {
                    return BackendSessionToken(id) { false }
                }
                val current = tokens.value
                current[id]?.let { return it }
                if (current.size >= MaximumSessions) {
                    failPeerAdmission()
                    return BackendSessionToken(id) { false }
                }
                val token = wrap(BackendSessionToken(id))
                if (tokens.compareAndSet(current, current + (id to token))) {
                    if (generation != activeGeneration || backendEventOverflow.value?.generation == generation) {
                        retireToken(token)
                        return BackendSessionToken(id) { false }
                    }
                    return token
                }
            }
        }
        private fun resolve(source: BackendSessionToken): BackendSessionToken? {
            val token = tokens.value[source.sessionId] ?: return null
            return token.takeIf { it.backendToken === source.backendToken && it.isCurrent() }
        }
        override fun onSessionOpened(token: BackendSessionToken, maximumUpdateValueLength: Int?) {
            val source = token.backendToken
            if (generation != activeGeneration || !source.isCurrent() || backendEventOverflow.value?.generation == generation) return
            var installed: BackendSessionToken
            while (true) {
                if (generation != activeGeneration || !source.isCurrent() || backendEventOverflow.value?.generation == generation) return
                val current = tokens.value
                if (source.sessionId !in current && current.size >= MaximumSessions) {
                    source.retire()
                    failPeerAdmission()
                    return
                }
                installed = current[source.sessionId]?.takeIf { it.backendToken === source } ?: wrap(source)
                val next = current + (source.sessionId to installed)
                if (tokens.compareAndSet(current, next)) {
                    // Retirement racing installation cannot retire the previous owner. A
                    // rejected candidate restores it only while it still owns this slot.
                    if (!source.isCurrent() || generation != activeGeneration) {
                        tokens.compareAndSet(next, current)
                        return
                    }
                    break
                }
            }
            submit(BackendEvent.SessionOpened(generation, source.sessionId, maximumUpdateValueLength, installed))
        }
        override fun onSessionOpened(
            sessionId: PeripheralSessionId,
            maximumUpdateValueLength: Int?,
        ) {
            onSessionOpened(tokenFor(sessionId), maximumUpdateValueLength)
        }

        override fun onSessionClosed(sessionId: PeripheralSessionId, cause: Throwable?) {
            tokens.value[sessionId]?.let { onSessionClosed(it, cause) }
        }
        override fun onSessionClosed(token: BackendSessionToken, cause: Throwable?) {
            if (generation != activeGeneration) return
            val current = tokens.value
            val owned = current[token.sessionId]?.takeIf { it.backendToken === token.backendToken } ?: return
            owned.backendToken.retire()
            owned.retire()
            tokens.compareAndSet(current, current - token.sessionId)
            submit(BackendEvent.SessionClosed(generation, token.sessionId, cause, owned))
        }
        override fun onSubscriptionsChanged(sessionId: PeripheralSessionId, subscriptions: Set<GattCharacteristicId>) {
            onSubscriptionsChanged(tokenFor(sessionId), subscriptions)
        }
        override fun onSubscriptionsChanged(token: BackendSessionToken, subscriptions: Set<GattCharacteristicId>) {
            resolve(token)?.let { submit(BackendEvent.SubscriptionsChanged(generation, token.sessionId, subscriptions.toSet(), it)) }
        }
        override fun onMaximumUpdateValueLengthChanged(sessionId: PeripheralSessionId, maximumUpdateValueLength: Int?) {
            onMaximumUpdateValueLengthChanged(tokenFor(sessionId), maximumUpdateValueLength)
        }
        override fun onMaximumUpdateValueLengthChanged(token: BackendSessionToken, maximumUpdateValueLength: Int?) {
            resolve(token)?.let { submit(BackendEvent.MaximumUpdateValueLengthChanged(generation, token.sessionId, maximumUpdateValueLength, it)) }
        }
        override fun onNotificationReady(readiness: NotificationReadiness) {
            submit(BackendEvent.NotificationReady(generation, readiness, (readiness as? NotificationReadiness.Session)?.let { tokens.value[it.sessionId] }))
        }
        override fun onNotificationReady(token: BackendSessionToken) {
            resolve(token)?.let { submit(BackendEvent.NotificationReady(generation, NotificationReadiness.Session(token.sessionId), it)) }
        }
        override fun onRequest(request: BackendGattServerRequest) = onRequest(tokenFor(request.sessionId), request)
        override fun onRequest(token: BackendSessionToken, request: BackendGattServerRequest) {
            val owned = resolve(token)
            if (generation != activeGeneration || owned?.isCurrent() != true || backendEventOverflow.value?.generation == generation) {
                // Backends retain immutable native response targets, so a late request can
                // receive its terminal error without granting it replacement authority.
                runCatching { request.responder?.respond(GattResponseStatus.UnlikelyError, null) }
                if (generation == activeGeneration && owned?.isCurrent() == true) emitRequestDropped(request)
                return
            }
            val permit = requestAdmission.acquire(request.payloadBytes, request.responder != null)
            if (permit == null) {
                runCatching { request.responder?.respond(GattResponseStatus.UnlikelyError, null) }
                emitRequestDropped(request)
                return
            }
            val responseHandle = request.responder?.let { responder ->
                DefaultGattResponseHandle { status, value ->
                    if (generation == activeGeneration && owned.isCurrent()) responder.respond(status, value)
                }
            }
            val deadlineJob = responseHandle?.let {
                scheduleResponseDeadline(request.sessionId, request.requestType, it, responseDeadline, owned, generation, permit)
            }
            val registeredRequest = RegisteredBackendRequest(generation, owned, request, responseHandle, deadlineJob, permit)
            if (requestIngressChannel.trySend(registeredRequest).isFailure) {
                deadlineJob?.cancel()
                responseHandle?.tryExpire(GattResponseStatus.UnlikelyError)
                permit.delivered()
                if (generation == activeGeneration && owned.isCurrent()) emitRequestDropped(request)
            }
        }

        override fun onPlatformFailure(token: BackendSessionToken, cause: Throwable) {
            resolve(token)?.let { submit(BackendEvent.PlatformFailure(generation, cause, it)) }
        }

        override fun onResourceOverflow(cause: Throwable) {
            if (generation != activeGeneration) return
            val failure = PeripheralLifecycleException("Peripheral backend resource capacity exceeded").also { it.addSuppressed(cause) }
            backendEventOverflow.compareAndSet(null, BackendEventOverflow(generation, failure))
        }

        override fun onPlatformFailure(cause: Throwable) {
            submit(BackendEvent.PlatformFailure(generation, cause))
        }

        private fun submit(event: BackendEvent) {
            submitBackendEvent(event)
        }
    }

    private sealed interface BackendEvent {
        val generation: Long

        data class SessionOpened(
            override val generation: Long,
            val sessionId: PeripheralSessionId,
            val maximumUpdateValueLength: Int?,
            val token: BackendSessionToken,
        ) : BackendEvent

        data class SessionClosed(
            override val generation: Long,
            val sessionId: PeripheralSessionId,
            val cause: Throwable?,
            val token: BackendSessionToken,
        ) : BackendEvent

        data class SubscriptionsChanged(
            override val generation: Long,
            val sessionId: PeripheralSessionId,
            val subscriptions: Set<GattCharacteristicId>,
            val token: BackendSessionToken?,
        ) : BackendEvent

        data class MaximumUpdateValueLengthChanged(
            override val generation: Long,
            val sessionId: PeripheralSessionId,
            val maximumUpdateValueLength: Int?,
            val token: BackendSessionToken?,
        ) : BackendEvent

        data class NotificationReady(
            override val generation: Long,
            val readiness: NotificationReadiness,
            val token: BackendSessionToken?,
        ) : BackendEvent

        data class PlatformFailure(
            override val generation: Long,
            val cause: Throwable,
            val token: BackendSessionToken? = null,
        ) : BackendEvent

        data class InactivityExpired(
            override val generation: Long,
            val sessionId: PeripheralSessionId,
            val token: Long,
        ) : BackendEvent
    }

    private companion object {
        const val MaximumSessions = 256
        const val DefaultBufferCapacity = 64
        // Accommodates readiness bursts while keeping aggregate ingress finite.
        const val DefaultBackendEventCapacity = 256
        const val NoGeneration = -1L
    }

    private data class BackendEventOverflow(
        val generation: Long,
        val cause: PeripheralLifecycleException,
    )

    private data class AdmittedPublicRequest(
        val request: GattServerRequest,
        val token: BackendSessionToken,
        val permit: PeripheralRequestAdmission.Permit,
    )

    private data class RegisteredBackendRequest(
        val generation: Long,
        val token: BackendSessionToken,
        val request: BackendGattServerRequest,
        val responseHandle: DefaultGattResponseHandle?,
        val deadlineJob: Job?,
        val permit: PeripheralRequestAdmission.Permit,
        var publicQueued: Boolean = false,
    )
}
