package com.allsync.notify

import com.allsync.data.model.NotifyWhen
import com.allsync.sync.RunState
import org.junit.Assert.assertEquals
import org.junit.Test

class EndNoticeTest {
    @Test
    fun success_only_when_always() {
        assertEquals(EndNotice.Result, endNotice(RunState.Success, NotifyWhen.Always, true))
        assertEquals(EndNotice.None, endNotice(RunState.Success, NotifyWhen.OnError, true))
        assertEquals(EndNotice.None, endNotice(RunState.Success, NotifyWhen.Never, true))
    }

    @Test
    fun issues_unless_never_or_setting_off() {
        for (s in listOf(RunState.Partial, RunState.Conflicts, RunState.Failed)) {
            assertEquals(EndNotice.Issue, endNotice(s, NotifyWhen.OnError, true))
            assertEquals(EndNotice.Issue, endNotice(s, NotifyWhen.Always, true))
            assertEquals(EndNotice.None, endNotice(s, NotifyWhen.Never, true))
            assertEquals(EndNotice.None, endNotice(s, NotifyWhen.Always, false))
        }
    }

    @Test
    fun stopped_or_interrupted_runs_say_nothing() {
        for (s in listOf(RunState.Cancelled, RunState.Interrupted, RunState.Running, RunState.Paused)) {
            assertEquals(EndNotice.None, endNotice(s, NotifyWhen.Always, true))
        }
    }
}
