package com.allsync.storage.local

import com.allsync.storage.UnimplementedStorageClient
import java.io.File

/**
 * Le stockage « Téléphone » (lot B, docs/spec/etape2.md §4 et §11) : `java.io.File` sous [root], grâce à
 * MANAGE_EXTERNAL_STORAGE. Signature du constructeur figée (appelée par
 * [com.allsync.storage.DefaultStorageClientFactory]).
 *
 * @param root racine du stockage partagé (`Environment.getExternalStorageDirectory()`, `/storage/emulated/0`) ; un
 *   dossier temporaire dans les tests.
 * @param hasAllFilesAccess vrai si l'accès à tous les fichiers est accordé (`Environment.isExternalStorageManager()`) ;
 *   faux → [com.allsync.storage.StorageError.AllFilesAccessMissing] à chaque opération.
 */
class LocalStorageClient(
    private val root: File,
    private val hasAllFilesAccess: () -> Boolean = { true },
) : UnimplementedStorageClient("Téléphone")
