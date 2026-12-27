package uk.co.findit.satnav

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

/**
 * Owns the app's state, so that guidance carries on when Android takes the screen's Activity away
 * while another app is in front (see [GuidanceService]).
 */
class FindItApp : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    val model: FindItViewModel by lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(this))[FindItViewModel::class.java]
    }
}
