package dev.ktv.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

/** Locally drawn track artwork. No remote thumbnails or programme information are implied. */
class PosterView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    var variant: Int = 0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val colors = arrayOf(
        0xff2475ff.toInt(), 0xff00a79d.toInt(), 0xff8554ed.toInt(),
        0xff1568db.toInt(), 0xff107696.toInt(), 0xff317953.toInt(),
    )

    private val lights = DashPathEffect(floatArrayOf(2f, 5f), 1f)
    private val sky = colors.map { color ->
        RadialGradient(420f, 130f, 385f, color, 0xff13213b.toInt(), Shader.TileMode.CLAMP)
    }
    private val shade = LinearGradient(120f, 290f, 530f, 115f,
        intArrayOf(0xff0e192a.toInt(), 0xe5111d33.toInt(), 0x0013213b),
        floatArrayOf(0f, .31f, 1f), Shader.TileMode.CLAMP)
    private val lower = LinearGradient(0f, 230f, 0f, 408f, 0x00081024, 0x88081024.toInt(), Shader.TileMode.CLAMP)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val base = colors[variant.mod(colors.size)]
        canvas.save()
        canvas.scale(width / 600f, height / 400f)
        path.reset()
        path.addRoundRect(0f, 0f, 600f, 400f, 18f, 18f, Path.Direction.CW)
        canvas.clipPath(path)
        canvas.drawColor(0xff14213b.toInt())
        ink.reset()
        ink.isAntiAlias = true
        ink.shader = sky[variant.mod(colors.size)]
        canvas.drawRect(0f, 0f, 600f, 400f, ink)
        ink.shader = null

        // Stadium arcs and fine floodlights around the bend.
        ink.style = Paint.Style.STROKE
        for (i in 0..23) {
            ink.color = if (i % 6 == 0) 0x409accff else 0x24bcdfff
            ink.strokeWidth = if (i % 6 == 0) 1.3f else .55f
            path.reset()
            path.moveTo(0f, 110f + i * 3f)
            path.cubicTo(240f, 152f + i * 2f, 545f, 103f + i * 1.9f, 620f, -46f + i * 5.6f)
            canvas.drawPath(path, ink)
        }
        ink.color = 0xbde9ffff.toInt()
        ink.strokeWidth = 2f
        ink.pathEffect = lights
        path.reset()
        path.moveTo(14f, 110f)
        path.cubicTo(240f, 152f, 545f, 103f, 620f, -46f)
        canvas.drawPath(path, ink)
        ink.pathEffect = null

        ink.style = Paint.Style.FILL
        ink.color = 0xff102e52.toInt()
        path.reset()
        path.moveTo(-20f, 165f)
        path.cubicTo(210f, 140f, 415f, 149f, 674f, 78f)
        path.lineTo(655f, 420f)
        path.lineTo(-20f, 420f)
        path.close()
        canvas.drawPath(path, ink)

        // Draw each lane as a closed ribbon between two neighbouring curves.
        for (i in 0..8) {
            val j = i + 1
            path.reset()
            path.moveTo(-40f, 200f - i * 4)
            path.cubicTo(460f + i * 13, 116f - i * 4, 428f + i * 51,
                207f - i * 10, 165f + i * 86, 425f)
            path.lineTo(165f + j * 86, 425f)
            path.cubicTo(428f + j * 51, 207f - j * 10, 460f + j * 13,
                116f - j * 4, -40f, 200f - j * 4)
            path.close()
            ink.style = Paint.Style.FILL
            ink.color = if (i % 2 == 0) base else Color.rgb(
                Color.red(base) * 4 / 5, Color.green(base) * 4 / 5, Color.blue(base) * 4 / 5,
            )
            canvas.drawPath(path, ink)
        }
        ink.style = Paint.Style.STROKE
        for (i in 0..9) {
            path.reset()
            path.moveTo(-40f, 200f - i * 4)
            path.cubicTo(460f + i * 13, 116f - i * 4, 428f + i * 51,
                207f - i * 10, 165f + i * 86, 425f)
            ink.strokeWidth = if (i == 4) 4f else 1.7f
            ink.color = if (i == 4) 0xffc1fc62.toInt() else 0xbbeaffff.toInt()
            canvas.drawPath(path, ink)
        }
        ink.style = Paint.Style.FILL
        ink.shader = shade
        canvas.drawRect(0f, 0f, 600f, 400f, ink)
        ink.shader = lower
        canvas.drawRect(0f, 0f, 600f, 400f, ink)
        canvas.restore()
    }
}
