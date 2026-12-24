package com.njfu.schedule

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/** Exercises packaged (not desktop) Python and the actual skill assets, without a network connection. */
@RunWith(AndroidJUnit4::class)
class EmbeddedAcademicTest {
    @Test fun tabsReachPackagedAcademicParserWithOfflineTransport() = runSuite("test_academic_entry")
    @Test fun schoolDataShapesWithBundledInterpreter() = runSuite("test_academic_layui")
    @Test fun pacedSchoolQueriesWithBundledInterpreter() = runSuite("test_jwxt_pacing")

    private fun runSuite(moduleName: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val dir = Files.createTempDirectory(ctx.cacheDir.toPath(), "synthetic-academic-").toFile()
        try {
            val script = File(dir, "src/test/python/$moduleName.py")
            script.parentFile!!.mkdirs()
            inst.context.assets.open("academic-qa/$moduleName.py").use { input ->
                script.outputStream().use { input.copyTo(it) }
            }
            for (name in listOf("SKILL.md", "references/tools.md")) {
                val file = File(dir, "src/main/assets/skills/njfu-mcp/$name")
                file.parentFile!!.mkdirs()
                ctx.assets.open("skills/njfu-mcp/$name").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
            }
            if (!Python.isStarted()) Python.start(AndroidPlatform(ctx.applicationContext))
            val bi = Python.getInstance().getModule("builtins")
            val ns = bi.callAttr("dict")
            ns.callAttr("__setitem__", "fixture", script.absolutePath)
            ns.callAttr("__setitem__", "temp_root", dir.absolutePath)
            ns.callAttr("__setitem__", "fixture_name", moduleName)
            bi.callAttr("exec", """
                import importlib.util, socket, sys, tempfile, unittest
                from unittest.mock import patch
                old_path, old_tmp = sys.path[:], tempfile.tempdir
                try:
                    tempfile.tempdir = temp_root
                    def offline(*args, **kwargs):
                        raise AssertionError("unexpected external socket in transport fixture")
                    with patch.object(socket.socket, 'connect', offline), patch.object(socket.socket, 'connect_ex', offline):
                        spec = importlib.util.spec_from_file_location(fixture_name, fixture)
                        module = importlib.util.module_from_spec(spec)
                        sys.modules[fixture_name] = module
                        spec.loader.exec_module(module)
                        result = unittest.defaultTestLoader.loadTestsFromModule(module).run(unittest.TestResult())
                    count = result.testsRun
                    failures = '\n'.join(t[1] for t in result.errors + result.failures)
                    skipped_count = len(result.skipped)
                finally:
                    sys.modules.pop(fixture_name, None)
                    sys.path[:] = old_path
                    tempfile.tempdir = old_tmp
            """.trimIndent(), ns)
            val count = ns.callAttr("__getitem__", "count").toInt()
            assertTrue("No synthetic cases were loaded", count > 0)
            assertEquals("Cases unexpectedly skipped", 0, ns.callAttr("__getitem__", "skipped_count").toInt())
            assertEquals("Bundled Android Python fixture $moduleName", "", ns.callAttr("__getitem__", "failures").toString())
            Log.i("EmbeddedAcademicQA", "$moduleName: $count synthetic cases passed")
        } finally {
            dir.deleteRecursively()
        }
    }
}
