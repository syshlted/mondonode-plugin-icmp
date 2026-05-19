package com.systemhalted.mondonode.plugin.icmp

import android.app.Activity
import android.os.Bundle
import com.systemhalted.mondonode.billing.BillingGateway

class AboutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BillingGateway.launch(
            activity = this,
            pluginName = "ICMP Monitor",
            pluginDescription = "Periodic ICMP ping monitor for network reachability.",
            githubUrl = "https://github.com/syshlted/mondonode-plugin-icmp",
            playStoreUrl = "https://play.google.com/store/apps/details?id=com.systemhalted.mondonode.plugin.icmp",
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        BillingGateway.teardown(this)
    }
}
