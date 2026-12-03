package com.zepdriver.pinet

import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.zepdriver.pinet.ui.PiNetRoot
import com.zepdriver.pinet.vm.PiNetViewModel

/**
 * The only activity. Also the target of USB_DEVICE_ATTACHED for network
 * adapters (res/xml/usb_device_filter.xml); singleTask, so a second cable
 * event comes to [onNewIntent] instead of a second copy of the app.
 */
class MainActivity : ComponentActivity() {
    private val viewModel: PiNetViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PiNetRoot(viewModel) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) viewModel.onUsbAttached()
    }

    override fun onStart() {
        super.onStart()
        viewModel.onStart()
    }

    override fun onStop() {
        viewModel.onStop()
        super.onStop()
    }
}
