// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.*
import io.airpilot.android.service.AgentForegroundService
import io.airpilot.android.service.SessionLimits

internal fun showDurationSettings(a: Activity) {
    val pad = (20 * a.resources.displayMetrics.density).toInt()
    val box = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(pad,pad/2,pad,pad/2)
    }
    fun label(value: String) = TextView(a).apply {
        text = value
        textSize = 16f
        box.addView(this)
    }
    fun slider(title: String, scheduled: Boolean): SeekBar {
        val text = label(title)
        return SeekBar(a).apply {
            max = 120
            contentDescription = title
            fun render(n: Int) { text.text = title + "  ·  " + if(n == 0) "بلا حد زمني" else "$n دقيقة" }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, n: Int, user: Boolean) = render(n)
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
            progress = SessionLimits.minutes(a,scheduled)
            render(progress)
            box.addView(this, -1, pad * 3)
        }
    }
    val manual = slider("الجلسات اليدوية",false)
    val scheduled = slider("الجلسات المجدولة",true)
    val lock = Switch(a).apply {
        text = "إنهاء الجلسة عند قفل الشاشة"
        isChecked = SessionLimits.stopOnLock(a)
        box.addView(this,-1,pad*3)
    }
    label("من ٠ إلى ١٢٠ دقيقة. الصفر يلغي المؤقّت. التغيير يسري فور الحفظ من بداية الجلسة. عند استمرار الجلسة بعد القفل قد يظل الميكروفون نشطًا.").textSize = 14f
    val dialog = AlertDialog.Builder(a).setTitle("مدة الجلسة")
        .setView(ScrollView(a).apply { addView(box) })
        .setPositiveButton("حفظ",null).setNegativeButton("إلغاء",null).show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        fun save() {
            SessionLimits.save(a,manual.progress,scheduled.progress,lock.isChecked)
            dialog.dismiss()
        }
        if (AgentForegroundService.active?.wouldExpire(manual.progress,scheduled.progress) == true) {
            AlertDialog.Builder(a).setMessage("المدة الجديدة انتهت بالفعل. هل تريد حفظها وإنهاء الجلسة الآن؟")
                .setPositiveButton("حفظ وإنهاء") { _,_ -> save() }.setNegativeButton("رجوع",null).show()
        } else save()
    }
}
