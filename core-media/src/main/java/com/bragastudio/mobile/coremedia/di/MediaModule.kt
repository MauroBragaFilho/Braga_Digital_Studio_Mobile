package com.bragastudio.mobile.coremedia.di

import android.content.Context
import com.bragastudio.mobile.core.database.LutDao
import com.bragastudio.mobile.core.repository.LutRepository
import com.bragastudio.mobile.coremedia.persistence.LutRepositoryImpl
import com.bragastudio.mobile.coremedia.persistence.ParserLutContentValidator
import com.bragastudio.mobile.network.sharing.LutContentValidator
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object MediaModule {

    @Provides
    @Singleton
    fun provideLutRepository(
        lutDao: LutDao,
        @ApplicationContext context: Context,
    ): LutRepository = LutRepositoryImpl(lutDao, context)

    /** Conteúdo dos uploads de LUT do Link (core-network) conferido pelo LutParser daqui. */
    @Provides
    @Singleton
    fun provideLutContentValidator(): LutContentValidator = ParserLutContentValidator()
}
