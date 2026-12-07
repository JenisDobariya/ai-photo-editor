package com.photo_editor.my_photo_editor.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One face found on a photo by [com.photo_editor.my_photo_editor.repository.PeopleRepository].
 * The box is stored as fractions of the upright photo (0..1) so it can be cropped from any
 * thumbnail size. [signature] is the on-device face descriptor used to group the same person.
 */
@Entity(tableName = "face_entry", indices = [Index("uri")])
class FaceEntry(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val uri: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** Face width in pixels on the scanned copy (bigger = clearer). */
    val quality: Float,
    /** Head turn left/right in degrees (0 = facing the camera). */
    @ColumnInfo(defaultValue = "0")
    val yaw: Float = 0f,
    val signature: ByteArray
)

/** Marks a photo version as scanned for faces (even when none were found). */
@Entity(tableName = "face_scan")
data class FaceScan(
    @PrimaryKey
    val uri: String,
    val dateAdded: Long,
    val size: Long
)
