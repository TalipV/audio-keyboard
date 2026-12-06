package dev.yazin.keyboard.keyboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import dev.yazin.keyboard.R
import java.io.File
import kotlin.math.abs

/**
 * One entry in the clipboard panel. [key] identifies it to the keyboard: the clip's key, or a dictation's chunk id.
 * [image] is set for a copied image, shown as a thumbnail.
 */
data class ClipItem(val text: String, val kind: Kind, val key: String, val image: File? = null) {
    enum class Kind { DICTATION, PINNED, RECENT }
}

/**
 * Gboard's clipboard panel (spec §8): back and the title in the toolbar row, then cards in two columns — pending
 * dictations (spec §7.3), pinned clips, recent clips. Tap pastes; long-press offers Pin / Delete. Mirrored for Arabic.
 */
class ClipboardSheet(
    private val view: View,
    private val icons: Icons,
    private val items: () -> List<ClipItem>,
    private val enabled: () -> Boolean,
    private val onPaste: (ClipItem) -> Unit,
    private val onPin: (ClipItem, Boolean) -> Unit,
    private val onDelete: (ClipItem) -> Unit,
    private val onBack: () -> Unit,
    /** The trash can in the header, once confirmed: every clip goes, pinned ones too (pending dictations stay). */
    private val onClearAll: () -> Unit = {},
) : Sheet {
    /** [rect] is in content coordinates, left to right from the area's leading edge. */
    private class Card(val item: ClipItem, val rect: RectF) {
        var layout: StaticLayout? = null
        /** The image's thumbnail, decoded once at about the card's size; null until drawn or if unreadable. */
        var thumb: Bitmap? = null
        var thumbTried = false
    }

    private class Header(val kind: ClipItem.Kind, val top: Float)

    private val ctx = view.context
    private val dp = ctx.resources.displayMetrics.density
    private val scroll = SheetScroll(view)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("google-sans", Typeface.NORMAL) }
    private var cards: List<Card> = emptyList()
    private var headers: List<Header> = emptyList()
    private var content = 0f
    private var builtFor = -1f
    private val area = RectF()
    private var rtl = false
    private var pressed: Card? = null
    private var actionsFor: Card? = null
    private var dragged = false
    private var onBackArrow = false
    private var onTrash = false
    /** The trash can was tapped: the header asks before anything is deleted. */
    private var confirmClear = false
    private var consumed = false
    private val longPress = Runnable {
        actionsFor = pressed
        pressed = null
        view.invalidate()
    }

    fun onOpen() {
        confirmClear = false
        refresh()
        scroll.scrollTo(0f)
    }

    /** The items changed (a copy, pin, delete, or a dictation arriving): lay out again. */
    fun refresh() {
        builtFor = -1f
        actionsFor = null
        view.invalidate()
    }

    override fun draw(c: Canvas, area: RectF, colors: KeyboardColors, rtl: Boolean) {
        this.area.set(area)
        this.rtl = rtl
        if (builtFor != area.width()) build(area.width())
        val body = body()
        scroll.max = content - body.height()
        scroll.step()
        drawHeaderRow(c, colors)
        c.save()
        c.clipRect(body)
        val top = body.top - scroll.y
        if (cards.isEmpty()) drawEmpty(c, body, colors)
        for (h in headers) drawSectionTitle(c, h, top, colors)
        for (card in cards) {
            val r = screenRect(card, top)
            if (r.bottom >= body.top && r.top <= body.bottom) drawCard(c, card, r, colors)
        }
        c.restore()
    }

    override fun onTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragged = false
                onBackArrow = false
                consumed = false
                val a = actionsFor
                if (a != null) { // the Pin / Delete pills are up: use one, or tap anywhere to close them
                    val hit = actionRects(a, screenRect(a, body().top - scroll.y)).indexOfFirst { it.contains(e.x, e.y) }
                    actionsFor = null
                    consumed = true
                    if (hit >= 0) actions(a)[hit].second()
                    view.invalidate()
                    return
                }
                if (confirmClear) { // the question is up: answer it, or tap anywhere else to drop it
                    val (yes, no) = confirmRects()
                    confirmClear = false
                    consumed = true
                    if (yes.contains(e.x, e.y)) onClearAll() else if (!no.contains(e.x, e.y) && !headerRow().contains(e.x, e.y)) consumed = false
                    view.invalidate()
                    if (consumed) return
                }
                if (headerRow().contains(e.x, e.y)) {
                    onBackArrow = abs(e.x - backX()) < Dimens.TOOLBAR_SLOT / 2 * dp
                    onTrash = hasClips() && abs(e.x - trashX()) < Dimens.TOOLBAR_SLOT / 2 * dp
                    return
                }
                scroll.down(e)
                pressed = cardAt(e.x, e.y)
                if (pressed != null) view.postDelayed(longPress, Dimens.CLIP_LONG_PRESS_MS)
                view.invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (consumed || onBackArrow) return
                scroll.move(e)
                if (scroll.dragging && !dragged) {
                    dragged = true
                    view.removeCallbacks(longPress)
                    pressed = null
                }
            }
            MotionEvent.ACTION_UP -> {
                view.removeCallbacks(longPress)
                if (consumed) return
                if (onBackArrow) return onBack()
                if (onTrash) {
                    onTrash = false
                    confirmClear = true
                    view.invalidate()
                    return
                }
                scroll.up(e)
                if (!dragged) pressed?.let { onPaste(it.item) }
                pressed = null
                view.invalidate()
            }
            MotionEvent.ACTION_CANCEL -> cancel()
        }
    }

    override fun cancel() {
        confirmClear = false
        onTrash = false
        view.removeCallbacks(longPress)
        pressed = null
        actionsFor = null
        scroll.cancel()
    }

    private fun build(width: Float) {
        val m = Dimens.CLIP_MARGIN * dp
        val gap = Dimens.CLIP_GAP * dp
        val w = (width - 2 * m - gap) / 2
        val h = Dimens.CLIP_CARD_HEIGHT * dp
        val header = Dimens.EMOJI_HEADER_HEIGHT * dp
        val list = items()
        val outCards = ArrayList<Card>()
        val outHeaders = ArrayList<Header>()
        var y = 0f
        for (kind in ClipItem.Kind.entries) {
            val group = list.filter { it.kind == kind }
            if (group.isEmpty()) continue
            outHeaders += Header(kind, y)
            y += header
            group.forEachIndexed { i, item ->
                if (i > 0 && i % 2 == 0) y += h + gap
                val left = m + (i % 2) * (w + gap)
                outCards += Card(item, RectF(left, y, left + w, y + h))
            }
            y += h + gap
        }
        cards = outCards
        headers = outHeaders
        content = y
        builtFor = width
    }

    private fun headerRow() = RectF(area.left, area.top, area.right, area.top + Dimens.TOOLBAR_HEIGHT * dp)

    private fun body() = RectF(area.left, headerRow().bottom, area.right, area.bottom)

    /** A content x (from the leading edge) on screen. */
    private fun sx(x: Float) = if (rtl) area.right - x else area.left + x

    private fun backX() = sx(Dimens.TOOLBAR_FIRST_CENTER * dp)

    /** The trash can at the trailing end of the header row. */
    private fun trashX() = sx(area.width() - Dimens.TOOLBAR_FIRST_CENTER * dp)

    /** Copied clips to delete (pending dictations aren't clips). */
    private fun hasClips() = items().any { it.kind != ClipItem.Kind.DICTATION }

    /** The question's "Delete all" and "Cancel" pills, at the trailing end of the header row. */
    private fun confirmRects(): Pair<RectF, RectF> {
        val row = headerRow()
        text.textSize = sp(Dimens.PANEL_PILL_SP)
        val pad = Dimens.PANEL_PILL_PAD * dp
        val h = Dimens.PANEL_PILL_HEIGHT * dp
        val gap = Dimens.CLIP_GAP * dp
        val yesW = text.measureText(ctx.getString(R.string.clip_clear_all)) + 2 * pad
        val noW = text.measureText(ctx.getString(android.R.string.cancel)) + 2 * pad
        val end = Dimens.CLIP_MARGIN * dp
        // laid out from the trailing edge: [Cancel][Delete all] (mirrored for RTL by sx)
        val yesA = sx(row.width() - end - yesW)
        val yesB = sx(row.width() - end)
        val noA = sx(row.width() - end - yesW - gap - noW)
        val noB = sx(row.width() - end - yesW - gap)
        val cy = row.centerY()
        return RectF(minOf(yesA, yesB), cy - h / 2, maxOf(yesA, yesB), cy + h / 2) to
            RectF(minOf(noA, noB), cy - h / 2, maxOf(noA, noB), cy + h / 2)
    }

    private fun screenRect(card: Card, top: Float): RectF {
        val a = sx(card.rect.left)
        val b = sx(card.rect.right)
        return RectF(minOf(a, b), top + card.rect.top, maxOf(a, b), top + card.rect.bottom)
    }

    private fun cardAt(x: Float, y: Float): Card? {
        val top = body().top - scroll.y
        return cards.firstOrNull { screenRect(it, top).contains(x, y) }
    }

    private fun actions(card: Card): List<Pair<String, () -> Unit>> = buildList {
        val kind = card.item.kind
        if (kind != ClipItem.Kind.DICTATION) {
            add(ctx.getString(if (kind == ClipItem.Kind.PINNED) R.string.clip_unpin else R.string.clip_pin) to { onPin(card.item, kind != ClipItem.Kind.PINNED) })
        }
        add(ctx.getString(R.string.clip_delete) to { onDelete(card.item) })
    }

    private fun actionRects(card: Card, r: RectF): List<RectF> {
        text.textSize = sp(Dimens.PANEL_PILL_SP)
        val labels = actions(card).map { it.first }
        val pad = Dimens.PANEL_PILL_PAD * dp
        val h = Dimens.PANEL_PILL_HEIGHT * dp
        val gap = Dimens.CLIP_GAP * dp
        val widths = labels.map { text.measureText(it) + 2 * pad }
        var x = r.centerX() - (widths.sum() + gap * (widths.size - 1)) / 2
        return widths.map { w -> RectF(x, r.centerY() - h / 2, x + w, r.centerY() + h / 2).also { x += w + gap } }
    }

    private fun drawHeaderRow(c: Canvas, colors: KeyboardColors) {
        val row = headerRow()
        val bx = backX()
        if (rtl) { c.save(); c.scale(-1f, 1f, bx, row.centerY()) } // the arrow points back, which is right in Arabic
        icons.draw(c, R.drawable.ic_arrow_back, bx, row.centerY(), Dimens.TOOLBAR_ICON, colors.toolbarIcon)
        if (rtl) c.restore()
        if (confirmClear) return drawConfirm(c, row, colors)
        text.textSize = sp(Dimens.CLIP_TITLE_SP)
        text.color = colors.label
        text.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        val fm = text.fontMetrics
        c.drawText(ctx.getString(R.string.clip_title), sx(Dimens.CLIP_TITLE_X * dp), row.centerY() - (fm.ascent + fm.descent) / 2, text)
        text.textAlign = Paint.Align.LEFT
        if (hasClips()) icons.draw(c, R.drawable.ic_trash, trashX(), row.centerY(), Dimens.TOOLBAR_ICON, colors.toolbarIcon)
    }

    /** "Delete all clips, pinned ones too?" with [Cancel] [Delete all] in place of the title and the trash can. */
    private fun drawConfirm(c: Canvas, row: RectF, colors: KeyboardColors) {
        val (yes, no) = confirmRects()
        text.textSize = sp(Dimens.PANEL_PILL_SP)
        text.color = colors.label
        text.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        val fm = text.fontMetrics
        val start = sx(Dimens.CLIP_TITLE_X * dp)
        val room = abs(minOf(no.left, no.right).let { if (rtl) start - maxOf(no.left, no.right) else it - start }) - Dimens.CLIP_GAP * dp
        val question = TextUtils.ellipsize(ctx.getString(R.string.clip_clear_all_confirm), text, room.coerceAtLeast(0f), TextUtils.TruncateAt.END).toString()
        c.drawText(question, start, row.centerY() - (fm.ascent + fm.descent) / 2, text)
        text.textAlign = Paint.Align.CENTER
        for ((r, label, strong) in listOf(Triple(no, ctx.getString(android.R.string.cancel), false), Triple(yes, ctx.getString(R.string.clip_clear_all), true))) {
            fill.color = if (strong) colors.accent else colors.letterKey
            c.drawRoundRect(r, r.height() / 2, r.height() / 2, fill)
            text.color = if (strong) colors.onAccent else colors.label
            c.drawText(label, r.centerX(), r.centerY() - (fm.ascent + fm.descent) / 2, text)
        }
        text.textAlign = Paint.Align.LEFT
    }

    private fun drawSectionTitle(c: Canvas, h: Header, top: Float, colors: KeyboardColors) {
        text.textSize = sp(Dimens.EMOJI_HEADER_SP)
        text.color = colors.hint
        text.letterSpacing = 0.1f
        text.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        val title = ctx.getString(when (h.kind) {
            ClipItem.Kind.DICTATION -> R.string.clip_section_dictation
            ClipItem.Kind.PINNED -> R.string.clip_section_pinned
            ClipItem.Kind.RECENT -> R.string.clip_section_recent
        })
        val fm = text.fontMetrics
        c.drawText(title, sx(Dimens.EMOJI_HEADER_X * dp), top + h.top + Dimens.EMOJI_HEADER_TEXT_Y * dp - (fm.ascent + fm.descent) / 2, text)
        text.letterSpacing = 0f
        text.textAlign = Paint.Align.LEFT
    }

    private fun drawCard(c: Canvas, card: Card, r: RectF, colors: KeyboardColors) {
        val radius = Dimens.CLIP_CARD_RADIUS * dp
        fill.color = if (card === pressed && !dragged) colors.letterKeyPressed else colors.letterKey
        c.drawRoundRect(r, radius, radius, fill)
        val pad = Dimens.CLIP_CARD_PAD * dp
        // Room for the corner badge (mic or pin) only on cards that have one.
        val badge = if (card.item.kind == ClipItem.Kind.RECENT) 0f else Dimens.CLIP_BADGE * dp
        if (card.item.image != null) {
            drawThumb(c, card, r, radius, colors)
        } else drawText(c, card, r, pad, badge, colors)
        val icon = when (card.item.kind) {
            ClipItem.Kind.DICTATION -> R.drawable.ic_mic
            ClipItem.Kind.PINNED -> R.drawable.ic_pin
            ClipItem.Kind.RECENT -> 0
        }
        if (icon != 0) icons.draw(c, icon, if (rtl) r.left + pad + badge / 2 else r.right - pad - badge / 2, r.top + pad + badge / 2, Dimens.CLIP_BADGE, colors.hint)
        if (card === actionsFor) drawActions(c, card, r, colors)
    }

    /** The image filling the card (centre-cropped, rounded corners), or the word "Image" if it can't be read. */
    private fun drawThumb(c: Canvas, card: Card, r: RectF, radius: Float, colors: KeyboardColors) {
        if (!card.thumbTried) {
            card.thumbTried = true
            card.thumb = card.item.image?.let { decode(it, r.width().toInt(), r.height().toInt()) }
        }
        val bmp = card.thumb
        if (bmp == null) {
            text.textSize = sp(Dimens.CLIP_SP)
            text.color = colors.hint
            text.textAlign = Paint.Align.CENTER
            val fm = text.fontMetrics
            c.drawText(ctx.getString(R.string.clip_image), r.centerX(), r.centerY() - (fm.ascent + fm.descent) / 2, text)
            text.textAlign = Paint.Align.LEFT
            return
        }
        val scale = maxOf(r.width() / bmp.width, r.height() / bmp.height)
        val sw = (r.width() / scale).toInt()
        val sh = (r.height() / scale).toInt()
        val src = Rect((bmp.width - sw) / 2, (bmp.height - sh) / 2, (bmp.width + sw) / 2, (bmp.height + sh) / 2)
        c.save()
        c.clipPath(Path().apply { addRoundRect(r, radius, radius, Path.Direction.CW) })
        c.drawBitmap(bmp, src, r, fill)
        c.restore()
    }

    /** Decodes [file] at the smallest power-of-two size still covering [w]×[h], so twenty screenshots stay cheap. */
    private fun decode(file: File, w: Int, h: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    private fun drawText(c: Canvas, card: Card, r: RectF, pad: Float, badge: Float, colors: KeyboardColors) {
        val layout = card.layout ?: run {
            val tp = TextPaint(text).apply { textSize = sp(Dimens.CLIP_SP); color = colors.label; letterSpacing = 0f }
            val s = card.item.text.take(400) // the card shows three lines at most
            StaticLayout.Builder.obtain(s, 0, s.length, tp, (r.width() - 2 * pad - badge).toInt().coerceAtLeast(1))
                .setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
                .also { card.layout = it }
        }
        c.save()
        c.translate(if (rtl) r.left + pad + badge else r.left + pad, r.top + pad)
        layout.draw(c)
        c.restore()
    }

    private fun drawActions(c: Canvas, card: Card, r: RectF, colors: KeyboardColors) {
        val radius = Dimens.CLIP_CARD_RADIUS * dp
        fill.color = colors.letterKeyPressed
        c.drawRoundRect(r, radius, radius, fill)
        val labels = actions(card).map { it.first }
        actionRects(card, r).forEachIndexed { i, pr ->
            fill.color = if (i == 0) colors.accent else colors.letterKey
            c.drawRoundRect(pr, pr.height() / 2, pr.height() / 2, fill)
            text.textSize = sp(Dimens.PANEL_PILL_SP)
            text.color = if (i == 0) colors.onAccent else colors.label
            text.textAlign = Paint.Align.CENTER
            val fm = text.fontMetrics
            c.drawText(labels[i], pr.centerX(), pr.centerY() - (fm.ascent + fm.descent) / 2, text)
        }
        text.textAlign = Paint.Align.LEFT
    }

    private fun drawEmpty(c: Canvas, body: RectF, colors: KeyboardColors) {
        val s = ctx.getString(if (enabled()) R.string.clip_empty else R.string.clip_off)
        val tp = TextPaint(text).apply { textSize = sp(Dimens.CLIP_SP); color = colors.hint; textAlign = Paint.Align.LEFT }
        val w = (body.width() - 48 * dp).toInt()
        val layout = StaticLayout.Builder.obtain(s, 0, s.length, tp, w).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        c.save()
        c.translate(body.centerX() - w / 2f, body.centerY() - layout.height / 2f)
        layout.draw(c)
        c.restore()
    }

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, ctx.resources.displayMetrics)
}
