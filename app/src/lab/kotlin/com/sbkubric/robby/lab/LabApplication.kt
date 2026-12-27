package com.sbkubric.robby.lab

import android.content.Context
import androidx.core.content.edit
import com.sbkubric.robby.RobbyApplication

/** The app of the lab build: the same one, with the sound settings of the stand's screen. */
internal class LabApplication : RobbyApplication() {
    public override val moduleTuning: LabTuning by lazy { LabTuning(Preferences()) }

    private inner class Preferences : LabTuning.Store {
        private val file = getSharedPreferences("lab_module_sound", Context.MODE_PRIVATE)
        override fun read(name: String): Int? = if (file.contains(name)) file.getInt(name, 0) else null
        override fun write(name: String, value: Int) = file.edit { putInt(name, value) }
    }
}
