package com.example.data

import com.example.data.db.ChargingDao
import com.example.data.db.ChargingSessionEntity
import com.example.data.db.TelemetrySampleEntity
import kotlinx.coroutines.flow.Flow

class ChargingRepository(private val dao: ChargingDao) {

    val allSessions: Flow<List<ChargingSessionEntity>> = dao.observeAllSessions()

    val activeSession: Flow<ChargingSessionEntity?> = dao.observeActiveSession()

    fun observeSession(sessionId: Long): Flow<ChargingSessionEntity?> =
        dao.observeSessionById(sessionId)

    fun observeSamples(sessionId: Long): Flow<List<TelemetrySampleEntity>> =
        dao.observeSamplesForSession(sessionId)

    suspend fun createSession(session: ChargingSessionEntity): Long =
        dao.insertSession(session)

    suspend fun updateSession(session: ChargingSessionEntity) =
        dao.updateSession(session)

    suspend fun addSample(sample: TelemetrySampleEntity) =
        dao.insertSample(sample)

    suspend fun deleteSession(sessionId: Long) =
        dao.deleteSessionById(sessionId)

    suspend fun getIncompleteSessions(): List<ChargingSessionEntity> =
        dao.getIncompleteSessions()

    /**
     * Discards trivial zero-delta sessions (e.g. 90% -> 90% brief plug-in or trickle wakeup)
     * instead of polluting charging history, or marks meaningful sessions as completed.
     */
    suspend fun finalizeOrDiscardSession(session: ChargingSessionEntity, endTimeMs: Long) {
        val isTrivialZeroDelta = session.endLevelPct <= session.startLevelPct &&
            (session.mahAdded < 80f || session.sampleCount < 10)
        if (isTrivialZeroDelta) {
            dao.deleteSessionById(session.id)
        } else {
            dao.updateSession(session.copy(endTimeMs = endTimeMs, isCompleted = true))
        }
    }

    suspend fun cleanupStaleIncompleteSessions(nowMs: Long = System.currentTimeMillis()) {
        val stale = dao.getIncompleteSessions()
        for (session in stale) {
            finalizeOrDiscardSession(session, session.endTimeMs.coerceAtMost(nowMs))
        }
    }

    suspend fun clearAllSessions() =
        dao.clearAllSessions()
}
