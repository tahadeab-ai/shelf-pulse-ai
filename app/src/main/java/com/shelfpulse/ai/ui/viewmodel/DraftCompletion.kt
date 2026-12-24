package com.shelfpulse.ai.ui.viewmodel

import kotlinx.coroutines.flow.MutableStateFlow

/** Commit may finish after the operator changes drafts. Clear only the exact saved snapshot. */
internal fun <T> completeSavedDraft(flow: MutableStateFlow<T>, saved: T, cleared: T): Boolean =
    flow.compareAndSet(saved, cleared)
