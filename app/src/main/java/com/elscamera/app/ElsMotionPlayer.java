package com.elscamera.app;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.io.IOException;

/** ELS: plays the video inside a motion photo, over and over until tapped, whatever gallery the
 *  phone has. The video is the last videoLength bytes of the file. */
class ElsMotionPlayer extends Dialog implements TextureView.SurfaceTextureListener {
    private static final String TAG = "ElsMotionPlayer";
    private final Uri photo;
    private final long videoLength;
    private FrameLayout frame;
    private TextureView view;
    private MediaPlayer player;
    private Surface surface;

    ElsMotionPlayer(Context context, Uri photo, long videoLength) {
        super(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        this.photo = photo;
        this.videoLength = videoLength;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        frame = new FrameLayout(getContext());
        frame.setBackgroundColor(Color.BLACK);
        frame.setContentDescription(getContext().getString(R.string.els_ui_motion_photo));
        frame.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
            }
        });
        view = new TextureView(getContext());
        view.setSurfaceTextureListener(this);
        frame.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        setContentView(frame);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        if( player != null ) // only its size changed
            return;
        surface = new Surface(texture);
        player = new MediaPlayer();
        try( ParcelFileDescriptor pfd = getContext().getContentResolver().openFileDescriptor(photo, "r") ) {
            if( pfd == null )
                throw new IOException("can't open the photo");
            player.setDataSource(pfd.getFileDescriptor(), pfd.getStatSize() - videoLength, videoLength);
            player.setSurface(surface);
            player.setLooping(true);
            player.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                @Override
                public void onVideoSizeChanged(MediaPlayer mp, int w, int h) {
                    fit(w, h);
                }
            });
            player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    mp.start();
                }
            });
            player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    failed("error " + what + ", " + extra);
                    return true;
                }
            });
            player.prepareAsync();
        }
        catch(IOException | RuntimeException e) {
            failed(e.getMessage());
        }
    }

    private void failed(String why) {
        Log.e(TAG, "can't play: " + why);
        ElsDiagnostics.event("motion photo: couldn't play it in ELS (" + why + ")");
        android.widget.Toast.makeText(getContext(), R.string.els_motion_none, android.widget.Toast.LENGTH_SHORT).show();
        dismiss();
    }

    private void fit(int w, int h) {
        if( w <= 0 || h <= 0 || frame.getWidth() == 0 )
            return;
        float scale = Math.min(frame.getWidth() / (float)w, frame.getHeight() / (float)h);
        view.setLayoutParams(new FrameLayout.LayoutParams(Math.round(w * scale), Math.round(h * scale), Gravity.CENTER));
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        release();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
    }

    @Override
    protected void onStop() {
        super.onStop();
        release();
    }

    private void release() {
        if( player != null ) {
            player.release();
            player = null;
        }
        if( surface != null ) {
            surface.release();
            surface = null;
        }
    }
}
