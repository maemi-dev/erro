                .setAudioFormat(fmt)
                .setBufferSizeInBytes(max(minBuf, chunkFrames * 4) * 4)
                .build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        } catch (e: Exception) {
            null
        }

        micRecord = if (hasMicPermission()) {
            try {
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    max(minBuf, chunkFrames * 2) * 4
                ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (e: Exception) {
                null
            }
        } else null

        hasAudio = sysRecord != null || micRecord != null
        if (!hasAudio) return

        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, chunkFrames * 4)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        audioCodec = codec

        sysRecord?.startRecording()
        micRecord?.startRecording()
    }

    private fun audioLoop() {
        val codec = audioCodec ?: return
        val info = MediaCodec.BufferInfo()
        val sysBuf = ShortArray(chunkFrames * 2)
        val micBuf = ShortArray(chunkFrames)
        val mixed = ShortArray(chunkFrames * 2)
        val baseUs = System.nanoTime() / 1000
        var framesTotal = 0L

        try {
            while (running) {
                val sysN = sysRecord?.read(sysBuf, 0, sysBuf.size) ?: 0
                val micN = micRecord?.read(micBuf, 0, micBuf.size) ?: 0
                if (sysN <= 0 && micN <= 0) {
                    Thread.sleep(20)
                    continue
                }
                if (sysN < sysBuf.size) sysBuf.fill(0.toShort(), max(sysN, 0), sysBuf.size)
                if (micN < micBuf.size) micBuf.fill(0.toShort(), max(micN, 0), micBuf.size)

                val sv = systemVolume.value
                val mv = micVolume.value
                for (i in 0 until chunkFrames) {
                    val m = micBuf[i] * mv
                    val l = sysBuf[2 * i] * sv + m
                    val r = sysBuf[2 * i + 1] * sv + m
                    mixed[2 * i] = l.coerceIn(-32768f, 32767f).toInt().toShort()
                    mixed[2 * i + 1] = r.coerceIn(-32768f, 32767f).toInt().toShort()
                }

                val inIdx = codec.dequeueInputBuffer(20_000)
                if (inIdx >= 0) {
                    val ib = codec.getInputBuffer(inIdx)!!
                    ib.clear()
                    ib.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(mixed)
                    val pts = baseUs + framesTotal * 1_000_000L / sampleRate
                    codec.queueInputBuffer(inIdx, 0, mixed.size * 2, pts, 0)
                    framesTotal += chunkFrames
                }
                drainAudio(codec, info)
            }
        } catch (_: IllegalStateException) {
        } catch (_: InterruptedException) {
        }
    }

    private fun drainAudio(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, 0)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    audioFormat = f
                    fullRecorder?.onAudioFormat(f)
                }
                idx >= 0 -> emit(false, codec, idx, info)
                else -> return
            }
        }
    }

    private fun saveClip() {
        val vf = videoFormat
        if (!running || vf == null) {
            toast("Inicie a gravação primeiro")
            return
        }
        val snap = ring.snapshot(clipWindowSec.value * 1_000_000L)
        if (snap == null) {
            toast("Buffer ainda vazio, aguarde 1–2s")
            return
        }
        val af = if (hasAudio) audioFormat else null
        ioExecutor.execute {
            val uri = writeClip(applicationContext, snap, vf, af)
            if (uri != null) {
                lastEvent.value = "Clipe salvo em Filmes/MadClip/Clips"
                clipSaved.tryEmit(true)
                toast("Clipe salvo ✓")
            } else {
                lastEvent.value = "Falha ao salvar o clipe"
                toast("Falha ao salvar o clipe")
            }
        }
    }

    private fun toast(msg: String) {
        mainHandler.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }
    }

    @Synchronized
    private fun stopCapture() {
        val wasRunning = running
        running = false

        runCatching { projection?.unregisterCallback(projectionCallback) }
        runCatching { audioThread?.join(500) }
        runCatching { videoThread?.join(500) }
        audioThread = null
        videoThread = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { projection?.stop() }
        projection = null

        videoCodec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        videoCodec = null
        runCatching { inputSurface?.release() }
        inputSurface = null

        audioCodec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        audioCodec = null
        sysRecord?.let { runCatching { it.stop() }; runCatching { it.release() } }
        micRecord?.let { runCatching { it.stop() }; runCatching { it.release() } }
        sysRecord = null
        micRecord = null

        fullRecorder?.stop()
        fullRecorder = null

        stopService(Intent(this, FloatingBubbleService::class.java))
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null

        ring.clear()
        isRecording.value = false
        bufferedSeconds.value = 0
        if (wasRunning) lastEvent.value = "Gravação finalizada"

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        fun svc(action: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, ScreenRecorderService::class.java).setAction(action), flags
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_madclip)
            .setContentTitle("MadClip")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(CompatConstant.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Salvar clipe", svc(ACTION_SAVE_CLIP, 1))
            .addAction(0, "Parar", svc(ACTION_STOP, 2))
            .build()
    }
}
