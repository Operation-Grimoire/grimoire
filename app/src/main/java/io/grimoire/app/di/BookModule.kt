package io.grimoire.app.di

import android.content.Context
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.grimoire.app.data.book.BookTextUpdater
import io.grimoire.app.util.isMainProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Module
@InstallIn(SingletonComponent::class)
object BookModule {
    /** Books imported by an earlier version get the text it left out; a book opened before its turn goes first. */
    @Provides
    @IntoSet
    fun bringBookTextsUpToDate(@ApplicationContext context: Context, books: dagger.Lazy<BookTextUpdater>): AppStartHook = AppStartHook {
        if (isMainProcess(context)) {
            ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) { books.get().bringAllUpToDate() }
        }
    }
}
