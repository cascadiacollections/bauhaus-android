package com.cascadiacollections.bauhaus.ui

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.cascadiacollections.bauhaus.R
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BauhausViewModelSaveImageTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var fakeApi: FakeBauhausApi
    private lateinit var fakeSettings: FakeSettingsRepository
    private lateinit var fakeScheduler: FakeWallpaperScheduler
    private lateinit var viewModel: BauhausViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeApi = FakeBauhausApi()
        fakeSettings = FakeSettingsRepository(RuntimeEnvironment.getApplication())
        fakeScheduler = FakeWallpaperScheduler()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        viewModel = BauhausViewModel(
            RuntimeEnvironment.getApplication(),
            fakeSettings,
            fakeApi,
            fakeScheduler,
            SavedStateHandle()
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `saveImageToGallery ignores duplicate calls while save is in flight`() = runTest {
        val gate = CompletableDeferred<Unit>()
        fakeApi.rawImageGate = gate
        fakeApi.shouldThrow = true

        val events = mutableListOf<SnackbarEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.snackbarEvent.collect { events.add(it) }
        }

        viewModel.saveImageToGallery()
        assertThat(viewModel.uiState.value.isSavingImage).isTrue()

        viewModel.saveImageToGallery()
        assertThat(fakeApi.rawImageCalls).isEqualTo(1)

        gate.complete(Unit)
        viewModel.uiState.first { !it.isSavingImage }
        assertThat(events).hasSize(1)
    }

    @Test
    fun `saveImageToGallery emits error snackbar and clears state on failure`() = runTest {
        fakeApi.throwIOException = true
        val events = mutableListOf<SnackbarEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.snackbarEvent.collect { events.add(it) }
        }

        viewModel.saveImageToGallery()
        viewModel.uiState.first { !it.isSavingImage }

        val expected = RuntimeEnvironment.getApplication().getString(R.string.error_network)
        assertThat(events.map { it.message }).containsExactly(expected)
        assertThat(viewModel.uiState.value.isSavingImage).isFalse()
    }

    @Test
    fun `saveImageToGallery writes bytes to MediaStore and clears IS_PENDING`() = runTest {
        val tempFile = withContext(Dispatchers.IO) {
            File.createTempFile("bauhaus-save", ".jpg").apply { deleteOnExit() }
        }
        val provider = Robolectric.buildContentProvider(FakeMediaStoreProvider::class.java)
            .create(MediaStore.AUTHORITY)
            .get()
        provider.backingFile = tempFile

        val snackbarDeferred = CompletableDeferred<SnackbarEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            snackbarDeferred.complete(viewModel.snackbarEvent.first())
        }

        viewModel.saveImageToGallery()
        val event = snackbarDeferred.await()
        viewModel.uiState.first { !it.isSavingImage }

        val expected = RuntimeEnvironment.getApplication().getString(R.string.image_saved)
        assertThat(event.message).isEqualTo(expected)
        assertThat(event.uri).isEqualTo(provider.insertedUri)
        assertThat(provider.lastUpdatedValues?.getAsInteger(MediaStore.Images.Media.IS_PENDING)).isEqualTo(0)
        assertThat(provider.deletedUris).isEmpty()
        val writtenBytes = withContext(Dispatchers.IO) { tempFile.readBytes() }
        assertThat(writtenBytes).isEqualTo(byteArrayOf(1, 2, 3))
    }

    @Test
    fun `saveImageToGallery deletes pending entry when stream open fails`() = runTest {
        val provider = Robolectric.buildContentProvider(FakeMediaStoreProvider::class.java)
            .create(MediaStore.AUTHORITY)
            .get()
        provider.backingFile = null

        val snackbarDeferred = CompletableDeferred<SnackbarEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            snackbarDeferred.complete(viewModel.snackbarEvent.first())
        }

        viewModel.saveImageToGallery()
        val event = snackbarDeferred.await()
        viewModel.uiState.first { !it.isSavingImage }

        val expected = RuntimeEnvironment.getApplication().getString(R.string.error_save_image)
        assertThat(event.message).isEqualTo(expected)
        assertThat(provider.deletedUris).containsExactly(provider.insertedUri)
        assertThat(viewModel.uiState.value.isSavingImage).isFalse()
    }

    class FakeMediaStoreProvider : ContentProvider() {
        var backingFile: File? = null
        val insertedUri: Uri = "content://${MediaStore.AUTHORITY}/external/images/media/42".toUri()
        var lastUpdatedValues: ContentValues? = null
        val deletedUris = mutableListOf<Uri>()

        override fun onCreate(): Boolean = true

        override fun insert(uri: Uri, values: ContentValues?): Uri = insertedUri

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = backingFile?.let {
            ParcelFileDescriptor.open(
                it,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE
            )
        }

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int {
            lastUpdatedValues = values?.let(::ContentValues)
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deletedUris += uri
            return 1
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? = null

        override fun getType(uri: Uri): String? = null
    }
}
