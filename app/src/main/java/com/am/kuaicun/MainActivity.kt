package com.am.kuaicun

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import com.am.kuaicun.ui.HomeScreen
import com.am.kuaicun.ui.KuaicunTheme
import com.am.kuaicun.ui.MainViewModel

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm.attachActivity(this)
        setContent {
            KuaicunTheme {
                HomeScreen(vm)
            }
        }
        // 等 Compose 视图挂到 android.R.id.content 后再处理分享文本（解析时才能加入 WebView）
        window.decorView.post { handleShare(intent) }
    }

    override fun onResume() {
        super.onResume()
        // 从「允许安装未知应用」授权页返回后，自动继续安装已下载的新版本
        vm.onResume()
    }

    override fun onDestroy() {
        vm.attachActivity(null)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            // 防止旋转/重建时重复解析
            setIntent(Intent(Intent.ACTION_MAIN))
            vm.shareText(text)
        }
    }
}