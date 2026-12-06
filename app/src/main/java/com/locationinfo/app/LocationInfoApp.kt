package com.locationinfo.app

import android.app.Application
import android.content.Context
import com.locationinfo.app.data.SnapshotServer

class LocationInfoApp : Application() {

  override fun onCreate() {
    super.onCreate()
    instance = this
    SnapshotServer.start()
  }

  companion object {
    lateinit var instance: LocationInfoApp
      private set

    fun context(): Context = instance.applicationContext
  }
}
