package com.noobexon.xposedfakelocation.data.model

import androidx.compose.runtime.Immutable

@Immutable
data class LockedLocation(
    val latitude: Double,
    val longitude: Double,
    val label: String = ""
)
