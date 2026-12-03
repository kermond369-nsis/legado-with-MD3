package io.legado.app.di

import io.legado.app.data.repository.MimoDirectorRepository
import io.legado.app.domain.gateway.MimoDirectorGateway
import io.legado.app.feature.readaloud.mimo.MimoVoiceStudioViewModel
import io.legado.app.help.readaloud.director.MimoBackgroundDirectorScheduler
import io.legado.app.help.readaloud.director.MimoChapterDirectorUseCase
import io.legado.app.help.readaloud.director.MimoRoleVoiceDesignUseCase
import io.legado.app.help.readaloud.mimo.MimoVoiceDesignClient
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

/**
 * MiMo TTS AI 导演剧本、角色造音色（voicedesign -> voiceclone）与工坊页面 DI 模块。
 * 保持 Gateway 接口显式绑定且零 Room Schema 改动。
 */
val mimoReadAloudModule = module {
    single<MimoDirectorGateway> { MimoDirectorRepository(androidContext()) }
    single { MimoVoiceDesignClient() }
    single {
        MimoRoleVoiceDesignUseCase(
            directorGateway = get(),
            cloudTtsEngineGateway = get(),
            voiceGateway = get(),
            bookKnowledgeGateway = get(),
            voiceDesignClient = get(),
        )
    }
    single {
        MimoChapterDirectorUseCase(
            directorGateway = get(),
            aiProfileGateway = get(),
            aiTextGateway = get(),
            cloudTtsEngineGateway = get(),
            chapterSpeechGateway = get(),
            bookKnowledgeGateway = get(),
            readSettingsGateway = get(),
            roleVoiceDesignUseCase = get(),
        )
    }
    single {
        MimoBackgroundDirectorScheduler(
            chapterDirectorUseCase = get(),
            directorGateway = get(),
            cloudTtsEngineGateway = get(),
        )
    }
    viewModel { (bookUrl: String) ->
        MimoVoiceStudioViewModel(
            bookUrl = bookUrl,
            directorGateway = get(),
            roleVoiceDesignUseCase = get(),
            chapterDirectorUseCase = get(),
            backgroundDirectorScheduler = get(),
            cloudTtsEngineGateway = get(),
            voiceGateway = get(),
            bookRepository = get(),
        )
    }
}
