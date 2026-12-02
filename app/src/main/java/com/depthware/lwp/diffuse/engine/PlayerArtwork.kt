package com.depthware.lwp.diffuse.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES20
import android.opengl.GLUtils
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.depthware.lwp.diffuse.v2.R

internal object PlayerArtwork {
    fun prepare(context: Context, bitmap: Bitmap?): Bitmap {
        if (bitmap == null || bitmap.isRecycled) {
            return BitmapFactory.decodeResource(context.resources, R.mipmap.album_monochrome)
        }
        val size = DiffusePlayer.ALBUM_FBO_SIZE
        return Bitmap.createScaledBitmap(bitmap, size, size, false)
    }

    // Call with the player's GL context current, on its render thread.
    fun upload(player: DiffusePlayer, bitmap: Bitmap, immediate: Boolean = false) {
        val pixmap = Pixmap(bitmap.width, bitmap.height, Pixmap.Format.RGB888)
        try {
            val texture = Texture(pixmap, true)
            try {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture.textureObjectHandle)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                player.setAlbumToBlur(texture, immediate)
            } finally {
                texture.dispose()
            }
        } finally {
            pixmap.dispose()
        }
    }
}
