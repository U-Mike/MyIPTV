package de.myiptv.tv.ui;

import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Zählt die über das Netz geladenen Bytes (Rate „Mbit/s“ im Player).
 *
 * Absichtlich in Java: Beim Umschalten schließt der alte Live-Puffer seine HTTP-Verbindung, während dessen
 * Lese-Thread noch liest – Media3 meldet dann dataSpec = null, obwohl der Parameter als „nie null“ gekennzeichnet
 * ist. Ein Kotlin-Listener prüft das und warf eine NullPointerException im Puffer-Thread = Absturz der App
 * (sie sprang zurück zur Senderliste, 16.12.2026). Java prüft nicht, hier ist die Angabe ohnehin unwichtig.
 */
@UnstableApi
final class NetCounter implements TransferListener {
    final AtomicLong bytes = new AtomicLong();

    @Override
    public void onTransferInitializing(DataSource source, DataSpec dataSpec, boolean isNetwork) {
    }

    @Override
    public void onTransferStart(DataSource source, DataSpec dataSpec, boolean isNetwork) {
    }

    @Override
    public void onBytesTransferred(DataSource source, DataSpec dataSpec, boolean isNetwork, int bytesTransferred) {
        if (isNetwork) bytes.addAndGet(bytesTransferred);
    }

    @Override
    public void onTransferEnd(DataSource source, DataSpec dataSpec, boolean isNetwork) {
    }
}
