package com.madclip.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private var projectionManager: MediaProjectionManager? = null
    private lateinit var startProjection: (Int, Intent?) -> Unit

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionManager = getSystemService(MediaProjectionManager::class.java)
        ensureNotificationChannel(this)

        val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                startProjection(result.resultCode, result.data)
            }
        }
        startProjection = { code, data -> 
            val i = Intent(this, ScreenRecorderService::class.java).apply {
                action = ScreenRecorderService.ACTION_START
                putExtra(ScreenRecorderService.EXTRA_RESULT_CODE, code)
                putExtra(ScreenRecorderService.EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(this, i)
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Color.Black, primary = Color(0xFF9D00FF))) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    var presetIndex by remember { mutableStateOf(1) }
                    val isRecording by ScreenRecorderService.isRecording.collectAsState()
                    val bufferSec by ScreenRecorderService.bufferedSeconds.collectAsState()

                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text("MadClip", color = Color(0xFF9D00FF), fontSize = 40.sp, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Status: ${if (isRecording) "Gravando (${bufferSec}s no buffer)" else "Parado"}", color = Color.Gray)
                        
                        Spacer(modifier = Modifier.height(40.dp))

                        if (!isRecording) {
                            Button(
                                onClick = {
                                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                                    }
                                    launcher.launch(projectionManager!!.createScreenCaptureIntent())
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF9D00FF)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            ) {
                                Text("Iniciar Gravação", fontSize = 18.sp)
                            }
                        } else {
                            Button(
                                onClick = {
                                    startService(Intent(this@MainActivity, ScreenRecorderService::class.java).apply { action = ScreenRecorderService.ACTION_STOP })
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color.DarkGray),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            ) {
                                Text("Parar Gravação", fontSize = 18.sp, color = Color.White)
                            }
                            
                            Spacer(modifier = Modifier.height(16.dp))
                            
                            Button(
                                onClick = {
                                    startService(Intent(this@MainActivity, ScreenRecorderService::class.java).apply { action = ScreenRecorderService.ACTION_SAVE_CLIP })
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF9D00FF)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            ) {
                                Text("Salvar Clipe Passado", fontSize = 18.sp)
                            }
                        }
                    }
                }
            }
        }
    }
                             }
