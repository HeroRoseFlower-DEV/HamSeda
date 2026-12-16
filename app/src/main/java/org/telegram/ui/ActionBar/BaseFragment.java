/*
 * Restricted BaseFragment host adapted for HamSeda from Telegram Android's
 * fragment lifecycle model. It owns a View, ActionBar reference and callbacks;
 * it does not depend on Telegram accounts, controllers, MTProto or storage.
 *
 * Original upstream project: Telegram for Android
 * Upstream revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later.
 * HamSeda changes: reduced lifecycle contract, no Telegram runtime services.
 */
package org.telegram.ui.ActionBar;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

public abstract class BaseFragment {
    private View fragmentView;
    private ActionBarLayout parentLayout;
    private boolean created;
    private boolean resumed;
    private boolean destroyed;

    public boolean onFragmentCreate() {
        return true;
    }

    public abstract View createView(Context context);

    public void onFragmentViewCreated(View view) {}
    public void onFragmentViewDestroyed() {}
    public void onResume() {}
    public void onPause() {}
    public void onFragmentDestroy() {}
    public void onThemeChanged() {}

    /** Return true when this fragment consumed Back (for example, to collapse search). */
    public boolean onBackPressed() {
        return false;
    }

    public ActionBar getActionBar() {
        return null;
    }

    public final View performCreate(Context context) {
        if (destroyed) {
            throw new IllegalStateException("A destroyed fragment cannot be reused");
        }
        if (created) return fragmentView;
        if (!onFragmentCreate()) return null;
        View view = createView(context);
        if (view == null) {
            throw new IllegalStateException(getClass().getSimpleName() + " returned a null view");
        }
        fragmentView = view;
        created = true;
        onFragmentViewCreated(view);
        return view;
    }

    public final View getFragmentView() {
        return fragmentView;
    }

    public final ActionBarLayout getParentLayout() {
        return parentLayout;
    }

    final void setParentLayout(ActionBarLayout layout) {
        parentLayout = layout;
    }

    final void performResume() {
        if (created && !destroyed && !resumed) {
            resumed = true;
            onResume();
        }
    }

    final void performPause() {
        if (resumed) {
            resumed = false;
            onPause();
        }
    }

    final void performDestroy() {
        if (destroyed) return;
        performPause();
        onFragmentDestroy();
        if (fragmentView != null) {
            if (fragmentView.getParent() instanceof ViewGroup) {
                ((ViewGroup) fragmentView.getParent()).removeView(fragmentView);
            }
            onFragmentViewDestroyed();
            fragmentView = null;
        }
        parentLayout = null;
        destroyed = true;
    }
}
