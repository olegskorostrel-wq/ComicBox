package com.comicbox.app

import android.app.Application
import com.comicbox.app.data.ComicRepository

class App : Application() {
    val repository by lazy { ComicRepository(this) }
}
