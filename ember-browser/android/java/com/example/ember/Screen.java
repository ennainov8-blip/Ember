package com.example.ember;

import android.view.View;

/** Layar penuh di atas halaman web: alamat, tab, pustaka, pengaturan. */
abstract class Screen {
    final MainActivity app;
    View view;

    Screen(MainActivity app) {
        this.app = app;
    }

    void onShown() {
    }

    void onClosed() {
    }
}
