package com.njfu.schedule

import org.junit.Assume.assumeTrue

/** 教务页面快照可能含有个人信息，只由本地测试环境提供。 */
internal fun Class<*>.readPrivateFixture(name: String): String {
    val fixture = getResource("/$name")
    assumeTrue("缺少本机教务页面快照 $name", fixture != null)
    return requireNotNull(fixture).readText(Charsets.UTF_8)
}
