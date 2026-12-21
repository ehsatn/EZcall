package app.ezcall.receiver

import android.content.Context
import android.view.View
import app.ezcall.android.SimRoutes
import com.google.android.material.button.MaterialButton
import app.ezcall.android.ModalSheetBuilder
import app.ezcall.shared.R as SharedR

internal fun callSimChoiceRequired(routes: SimRoutes?, alwaysAsk: Boolean): Boolean =
    routes?.requiresCallSelection == true || (alwaysAsk && (routes?.available(calls = true)?.size ?: 0) > 1)

internal class SimPicker(context: Context, private val calls: Boolean, private val changed: () -> Unit) :
    MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle) {
    var selected: Int? = null
    val request: Int? get() = selected
    val canUse: Boolean get() {
        val routes = ReceiverState.simRoutes
        if (calls && request == null) return routes?.requiresCallSelection != true
        val id = request ?: routes?.default(calls)
        return if (id == null) (routes?.available(calls)?.size ?: 0) < 2
        else routes?.available(calls)?.any { it.id == id } == true
    }

    init {
        isAllCaps = false
        setOnClickListener { open() }
    }

    fun render(ready: Boolean) {
        val routes = ReceiverState.simRoutes
        val available = routes?.available(calls).orEmpty()
        visibility = if (routes == null && selected == null) View.GONE else View.VISIBLE
        val displayed = request ?: routes?.default(calls)
        val label = available.firstOrNull { it.id == displayed }?.label ?: context.getString(when {
            request != null -> SharedR.string.ez_sim_unavailable
            !canUse -> SharedR.string.ez_sim_choose
            else -> SharedR.string.ez_sim_system
        })
        text = context.getString(SharedR.string.ez_sim_current, label)
        isEnabled = ready && available.isNotEmpty() && (available.size > 1 || selected != null || available.single().id != displayed)
    }

    private fun open() {
        val routes: SimRoutes = ReceiverState.simRoutes ?: return
        val available = routes.available(calls)
        val choices = listOf(context.getString(SharedR.string.ez_sim_default)) + available.map { it.label }
        val checked = if (selected == null) 0 else available.indexOfFirst { it.id == selected }.let { if (it < 0) -1 else it + 1 }
        ModalSheetBuilder(context).setTitle(SharedR.string.ez_sim_choose)
            .setSingleChoiceItems(choices.toTypedArray(), checked) { dialog, which ->
                selected = available.getOrNull(which - 1)?.id
                dialog.dismiss()
                changed()
            }.setNegativeButton(SharedR.string.ez_cancel, null).show()
    }
}
