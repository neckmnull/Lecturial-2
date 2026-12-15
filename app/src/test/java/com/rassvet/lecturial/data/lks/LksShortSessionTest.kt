package com.rassvet.lecturial.data.lks

import org.junit.Assert.assertEquals
import org.junit.Test

class LksShortSessionTest {
    @Test
    fun `the remember-me cookie never leaves the phone`() {
        assertEquals(
            "XSRF-TOKEN=x1; laravel_session=s2",
            withoutRemember("XSRF-TOKEN=x1; remember_web_59ba36addc2b2f9401580f014c7f58ea4e30989d=r3; laravel_session=s2"),
        )
        assertEquals("laravel_session=s2", withoutRemember(" remember_web_a=1;laravel_session=s2 ; ; "))
        assertEquals("", withoutRemember("remember_web_a=1"))
    }
}
