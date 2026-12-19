package com.allsync.util

import java.time.LocalDateTime

/**
 * L'heure de l'app : « il y a 8 min », « Aujourd’hui », temps restant… Le banc de captures et les tests la figent
 * pour que les écrans montrent l'heure des maquettes.
 */
object AppClock {
    @Volatile var now: () -> LocalDateTime = LocalDateTime::now

    fun now(): LocalDateTime = now.invoke()
}
