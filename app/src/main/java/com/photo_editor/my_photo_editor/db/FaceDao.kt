package com.photo_editor.my_photo_editor.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface FaceDao {
    @Query("SELECT * FROM face_scan")
    suspend fun getScans(): List<FaceScan>

    @Query("SELECT * FROM face_entry")
    suspend fun getFaces(): List<FaceEntry>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertScans(items: List<FaceScan>)

    @Insert
    suspend fun insertFaces(items: List<FaceEntry>)

    @Query("DELETE FROM face_entry WHERE uri IN (:uris)")
    suspend fun deleteFaces(uris: List<String>)

    @Query("DELETE FROM face_scan WHERE uri IN (:uris)")
    suspend fun deleteScans(uris: List<String>)

    /** Replaces everything known about these photos in one go. */
    @Transaction
    suspend fun saveScanned(scans: List<FaceScan>, faces: List<FaceEntry>) {
        val uris = scans.map { it.uri }
        deleteFaces(uris)
        insertFaces(faces)
        insertScans(scans)
    }

    @Query("DELETE FROM face_entry")
    suspend fun deleteAllFaces()

    @Query("DELETE FROM face_scan")
    suspend fun deleteAllScans()

    @Transaction
    suspend fun clearAll() {
        deleteAllFaces()
        deleteAllScans()
    }

    @Transaction
    suspend fun forget(uris: List<String>) {
        deleteFaces(uris)
        deleteScans(uris)
    }
}
