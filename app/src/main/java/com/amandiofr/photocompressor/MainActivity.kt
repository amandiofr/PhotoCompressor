package com.amandiofr.photocompressor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.amandiofr.photocompressor.ui.MainScreen
import com.amandiofr.photocompressor.ui.theme.PhotoCompressorTheme
import com.amandiofr.photocompressor.viewmodel.MainViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    // Lecture des photos et de leur position GPS (Android 10+) : même groupe pour le système,
    // donc une seule question. La position est obligatoire, sinon la compression l'effacerait.
    private val requiredPermissions = buildList {
        add(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_IMAGES
            else Manifest.permission.READ_EXTERNAL_STORAGE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Manifest.permission.ACCESS_MEDIA_LOCATION)
        // Au-delà, l'écriture est demandée photo par photo (createWriteRequest)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    private var granted by mutableStateOf(false)
    private var denied by mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            granted = hasPermissions()
            denied = !granted
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // L'appli n'a qu'un thème clair : icônes des barres système toujours sombres
        val barStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)

        granted = hasPermissions()
        if (savedInstanceState == null) {
            viewModel.onNewScreen()
            if (!granted) requestPermissions()
        } else {
            denied = savedInstanceState.getBoolean(KEY_DENIED)
        }
        setContent {
            PhotoCompressorTheme {
                if (granted) MainScreen(viewModel)
                else PermissionScreen(denied, onRetry = ::requestPermissions, onOpenSettings = ::openSettings)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onScreenVisible(true)
    }

    override fun onResume() {
        super.onResume()
        granted = hasPermissions() // au retour des réglages
    }

    override fun onStop() {
        viewModel.onScreenVisible(false)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_DENIED, denied)
    }

    private fun hasPermissions() =
        requiredPermissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun requestPermissions() {
        // La notification de progression (compression) dépend de POST_NOTIFICATIONS sur Android 13+ ;
        // on la demande ici sans bloquer l'accès à l'app si elle est refusée.
        val notifications =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS)
            else emptyList()
        permissionLauncher.launch((requiredPermissions + notifications).toTypedArray())
    }

    private fun openSettings() =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private companion object {
        const val KEY_DENIED = "denied"
    }
}

@Composable
private fun PermissionScreen(denied: Boolean, onRetry: () -> Unit, onOpenSettings: () -> Unit) {
    Scaffold { padding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(padding).padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("🔒", fontSize = 64.sp)
                Spacer(Modifier.height(16.dp))
                Text(
                    stringResource(R.string.permission_title),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center
                )
                if (denied) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.permission_denied),
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                    // Après deux refus, Android n'affiche plus la question : seuls les réglages le permettent
                    TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.open_settings)) }
                }
            }
        }
    }
}
