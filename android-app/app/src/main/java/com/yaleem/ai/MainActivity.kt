package com.yaleem.ai

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import com.yaleem.ai.ui.YaleemRoot
import com.yaleem.ai.ui.YaleemViewModel
import com.yaleem.ai.ui.theme.YaleemTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val viewModel = ViewModelProvider(this)[YaleemViewModel::class.java]
        setContent {
            YaleemTheme {
                YaleemRoot(viewModel)
            }
        }
    }
}
