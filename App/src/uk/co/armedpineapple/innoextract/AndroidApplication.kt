package uk.co.armedpineapple.innoextract

import android.app.Application
import com.google.android.material.color.DynamicColors

abstract class BaseApplication : Application() {

    fun initDaggerComponent(): ApplicationComponent {
        return DaggerApplicationComponent.builder().applicationModule(ApplicationModule(this))
            .build()
    }
}

class AndroidApplication : BaseApplication() {
    lateinit var component: ApplicationComponent

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        val component = initDaggerComponent()
        component.inject(this)
        this.component = component
    }
}

