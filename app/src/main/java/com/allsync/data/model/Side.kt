package com.allsync.data.model

/** Les deux bouts d'un job : le dossier local (téléphone) et le dossier distant (stockage réseau). */
enum class Side {
    Local,
    Remote,
    ;

    val other: Side get() = if (this == Local) Remote else Local
}
