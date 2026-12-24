package com.njfu.schedule

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class HomeAvatarTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun pickedPhotoSurvivesRemovalAndRemainsIsolatedByAccount() {
        val owner = UUID.randomUUID().toString()
        val file = File(context.cacheDir,"exports/$owner.png")
        try {
            file.parentFile!!.mkdirs()
            val source = Bitmap.createBitmap(1800,1200,Bitmap.Config.ARGB_8888)
            source.eraseColor(Color.MAGENTA)
            file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG,100,it)) }
            source.recycle()
            val uri = FileProvider.getUriForFile(context,context.packageName+".fileprovider",file)
            val resolver = context.contentResolver
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it,null,options) }
            Log.i("HomeAvatarQA","legacy sample after bounds read = ${options.inSampleSize}")
            val legacy = HomeAvatar.decodeLegacy(resolver,uri)!!
            assertTrue(legacy.width in 1..1024)
            val encoded = HomeAvatar.importImage(resolver,uri)!!
            val profile = HomeProfile(context,owner)
            assertTrue(profile.save(context,"昵称测试","班级测试",encoded))
            assertTrue(file.delete())
            val fresh = HomeProfile(context,owner)
            val bitmap = HomeAvatar.decode(fresh.avatar)!!
            assertEquals(256,bitmap.width)
            assertEquals(256,bitmap.height)
            val pixel = bitmap.getPixel(128,128)
            assertTrue(Color.red(pixel)>240 && Color.blue(pixel)>240 && Color.green(pixel)<10)
            assertEquals("昵称测试",fresh.name)
            assertEquals("班级测试",fresh.major)
            assertTrue(HomeProfile(context,owner+"-other").avatar.isEmpty())
            assertTrue(fresh.save(context,fresh.name,fresh.major,""))
            assertEquals("",HomeProfile(context,owner).avatar)
        } finally {
            file.delete()
            CampusVault.save(context,"home-profile:$owner",null)
        }
    }

    @Test fun invalidFileIsRejectedBeforeReplacingProfile() {
        val file = File(context.cacheDir,"exports/${UUID.randomUUID()}.png")
        try {
            file.parentFile!!.mkdirs()
            file.writeText("invalid")
            val uri=FileProvider.getUriForFile(context,context.packageName+".fileprovider",file)
            assertNull(HomeAvatar.importImage(context.contentResolver,uri))
            assertNull(HomeAvatar.importImage(context.contentResolver,Uri.fromFile(file)))
        } finally { file.delete() }
    }
}
