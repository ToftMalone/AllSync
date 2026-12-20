package com.allsync.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.util.NameForm
import com.allsync.util.storageRefFormat

/** Le nom d'un stockage avec son article, pour une phrase (règle : [com.allsync.util.StorageArticle]). */
@Composable
fun storageRef(name: String, form: NameForm = NameForm.Plain): String = stringResource(storageRefFormat(name, form), name)
