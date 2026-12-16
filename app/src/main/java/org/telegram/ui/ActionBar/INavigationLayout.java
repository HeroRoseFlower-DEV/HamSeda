/*
 * UI-only navigation contract adapted from Telegram for Android.
 * Upstream revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later.
 * HamSeda changes: only the local fragment-stack operations are retained;
 * Telegram account, drawer and multi-window services are intentionally absent.
 */
package org.telegram.ui.ActionBar;

import java.util.List;

public interface INavigationLayout {
    void presentFragment(BaseFragment fragment, boolean removeLast, boolean withoutAnimation);
    boolean closeLastFragment(boolean animated);
    BaseFragment getCurrentFragment();
    List<BaseFragment> getFragmentStack();
}
