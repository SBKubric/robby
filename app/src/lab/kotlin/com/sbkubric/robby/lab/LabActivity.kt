package com.sbkubric.robby.lab

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.AndroidViewModel
import com.sbkubric.robby.ui.theme.RobbyTheme

/** The stand's own entry point; `src/main` does not know about it. */
class LabActivity : ComponentActivity() {
    private val model: LabViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val stand = model.stand
        setContent { RobbyTheme { LabScreen(stand) } }
    }

    override fun onStart() {
        super.onStart()
        model.stand.enter(model)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) model.stand.leave(model)
    }
}

/** Lives as long as the screen does, a rotation included, so it stands for the screen towards the stand. */
internal class LabViewModel(application: Application) : AndroidViewModel(application) {
    val stand = LabStand.of(application)

    override fun onCleared() = stand.leave(this)
}
