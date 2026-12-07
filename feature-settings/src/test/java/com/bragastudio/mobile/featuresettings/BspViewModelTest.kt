package com.bragastudio.mobile.featuresettings

import android.content.Context
import com.bragastudio.mobile.core.domain.BspSettings
import com.bragastudio.mobile.core.domain.DeviceNaming
import com.bragastudio.mobile.core.domain.NdiSettings
import com.bragastudio.mobile.core.domain.SettingsRepository
import com.bragastudio.mobile.coremedia.bsp.BspTxt
import com.bragastudio.mobile.coremedia.domain.BspManager
import com.bragastudio.mobile.coremedia.domain.BspReceiver
import com.bragastudio.mobile.coremedia.domain.BspStats
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Fase 3: o nome da fonte BSP vem do próprio BSP (BspSettings), nunca do NDI, e é renomeável na tela do BSP. */
@OptIn(ExperimentalCoroutinesApi::class)
class BspViewModelTest {

    private val bsp = MutableStateFlow(BspSettings(cameraName = "Camera Palco"))
    private val ndi = MutableStateFlow(NdiSettings(cameraName = "Nome NDI"))
    private val repo = mockk<SettingsRepository>(relaxed = true).also {
        every { it.bspSettings } returns bsp
        every { it.ndiSettings } returns ndi
    }
    private val manager = mockk<BspManager>(relaxed = true).also {
        every { it.isBspActive } returns MutableStateFlow(false)
        every { it.receivers } returns MutableStateFlow(emptyList<BspReceiver>())
        every { it.captureFlowing } returns MutableStateFlow(false)
        every { it.stats } returns MutableStateFlow(BspStats())
        every { it.errorEvents } returns MutableSharedFlow()
    }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = BspViewModel(mockk<Context>(relaxed = true), repo, manager)

    @Test
    fun announcedNameComesFromTheBspSettingsNotFromTheNdi() = runTest(UnconfinedTestDispatcher()) {
        val vm = vm()
        backgroundScope.launch { vm.state.collect {} }
        val state = vm.state.first { it.cameraName == "Camera Palco" }
        assertEquals(BspTxt.instanceName(DeviceNaming.MACHINE_NAME, "Camera Palco"), state.announcedName)

        // renomear o NDI não mexe no BSP
        ndi.value = NdiSettings(cameraName = "Outro NDI")
        assertEquals("Camera Palco", vm.state.value.cameraName)

        // renomear o BSP muda o nome anunciado
        bsp.value = bsp.value.copy(cameraName = "Camera 2")
        assertEquals(BspTxt.instanceName(DeviceNaming.MACHINE_NAME, "Camera 2"), vm.state.value.announcedName)
    }

    @Test
    fun renameWritesTheBspNameOnlyWhenItChanges() = runTest(UnconfinedTestDispatcher()) {
        val vm = vm()
        backgroundScope.launch { vm.state.collect {} }
        vm.state.first { it.cameraName == "Camera Palco" }

        vm.setCameraName("  Camera Palco ")
        coVerify(exactly = 0) { repo.setBspCameraName(any()) }

        vm.setCameraName("Camera 2")
        coVerify(exactly = 1) { repo.setBspCameraName("Camera 2") }
        coVerify(exactly = 0) { repo.setNdiCameraName(any()) }
    }
}
