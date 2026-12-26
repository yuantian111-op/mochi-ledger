package com.mochi.ledger

import com.mochi.ledger.capture.ListenerStatus
import com.mochi.ledger.capture.RetryState
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ListenerStatusTest {
    @Test fun `撤权优先于残留的服务连接和所有重试状态`() {
        RetryState.entries.forEach { assertEquals(ListenerStatus.OFF, ListenerStatus.of(false, true, it)) }
    }
    @Test fun `只授权不能显示成功`() {
        RetryState.entries.forEach { assertNotEquals(ListenerStatus.LIVE, ListenerStatus.of(true, false, it)) }
    }
    @Test fun `重试超时和系统调用失败须分别提示`() {
        assertEquals(ListenerStatus.TIMEOUT, ListenerStatus.of(true, false, RetryState.TIMEOUT))
        assertEquals(ListenerStatus.REJECTED, ListenerStatus.of(true, false, RetryState.REJECTED))
        assertEquals(ListenerStatus.SECOND, ListenerStatus.of(true, false, RetryState.SECOND))
    }
    @Test fun `延迟接通时以实际连接覆盖超时和失败`() {
        RetryState.entries.forEach { assertEquals(ListenerStatus.LIVE, ListenerStatus.of(true, true, it)) }
    }
}
