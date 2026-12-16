/*
 * Restricted ActionBarLayout navigation host adapted for HamSeda.
 * It maintains a Telegram-style fragment stack and RTL-aware transitions while
 * keeping page data and operations in HamSeda. No Telegram account, MTProto,
 * message storage or notification runtime is imported.
 *
 * Upstream reference revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later.
 * HamSeda changes: reduced ViewGroup navigation host and lifecycle contract.
 */
package org.telegram.ui.ActionBar;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class ActionBarLayout extends FrameLayout implements INavigationLayout {
    private final ArrayList<BaseFragment> fragmentStack = new ArrayList<>();
    private AnimatorSet transitionAnimator;
    private boolean hostResumed;
    private boolean transitionInProgress;

    public ActionBarLayout(Context context) {
        this(context, null);
    }

    public ActionBarLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        setClipChildren(false);
        setClipToPadding(false);
        setFocusableInTouchMode(true);
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
    }

    @Override
    public void presentFragment(BaseFragment fragment, boolean removeLast, boolean withoutAnimation) {
        if (fragment == null) throw new IllegalArgumentException("fragment == null");
        finishTransition();
        if (removeLast && fragmentStack.size() > 1) removeTopImmediately();

        BaseFragment previous = getCurrentFragment();
        View previousView = previous == null ? null : previous.getFragmentView();
        if (previous != null) previous.performPause();

        fragment.setParentLayout(this);
        View nextView = fragment.performCreate(getContext());
        if (nextView == null) {
            fragment.setParentLayout(null);
            if (previous != null && hostResumed) previous.performResume();
            return;
        }
        if (nextView.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) nextView.getParent()).removeView(nextView);
        }
        nextView.setVisibility(VISIBLE);
        nextView.setAlpha(1.0f);
        nextView.setTranslationX(0.0f);
        addView(nextView, new FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        fragmentStack.add(fragment);
        if (hostResumed) fragment.performResume();

        if (previousView == null || withoutAnimation || !isLaidOut() || getWidth() <= 0) {
            if (previousView != null) previousView.setVisibility(INVISIBLE);
            nextView.setVisibility(VISIBLE);
            return;
        }
        animatePush(previousView, nextView);
    }

    private void animatePush(View outgoing, View incoming) {
        int direction = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? -1 : 1;
        float distance = Math.max(1, getWidth());
        incoming.setTranslationX(direction * distance * 0.10f);
        incoming.setAlpha(0.94f);
        outgoing.setVisibility(VISIBLE);
        transitionInProgress = true;

        ObjectAnimator incomingX = ObjectAnimator.ofFloat(incoming, View.TRANSLATION_X, 0.0f);
        ObjectAnimator incomingAlpha = ObjectAnimator.ofFloat(incoming, View.ALPHA, 1.0f);
        ObjectAnimator outgoingX = ObjectAnimator.ofFloat(outgoing, View.TRANSLATION_X,
            -direction * distance * 0.035f);
        ObjectAnimator outgoingAlpha = ObjectAnimator.ofFloat(outgoing, View.ALPHA, 0.96f);
        AnimatorSet set = new AnimatorSet();
        transitionAnimator = set;
        set.playTogether(incomingX, incomingAlpha, outgoingX, outgoingAlpha);
        set.setDuration(220L);
        set.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                transitionInProgress = false;
                transitionAnimator = null;
                outgoing.setTranslationX(0.0f);
                outgoing.setAlpha(1.0f);
                outgoing.setVisibility(INVISIBLE);
                incoming.setTranslationX(0.0f);
                incoming.setAlpha(1.0f);
                incoming.setVisibility(VISIBLE);
            }
        });
        set.start();
    }

    @Override
    public boolean closeLastFragment(boolean animated) {
        finishTransition();
        if (fragmentStack.size() <= 1) return false;
        BaseFragment outgoingFragment = getCurrentFragment();
        BaseFragment incomingFragment = fragmentStack.get(fragmentStack.size() - 2);
        View outgoing = outgoingFragment.getFragmentView();
        View incoming = incomingFragment.getFragmentView();
        outgoingFragment.performPause();
        incoming.setVisibility(VISIBLE);

        if (!animated || !isLaidOut() || getWidth() <= 0) {
            removeTopImmediately();
            if (hostResumed) incomingFragment.performResume();
            return true;
        }
        animatePop(outgoingFragment, incomingFragment, outgoing, incoming);
        return true;
    }

    private void animatePop(BaseFragment outgoingFragment, BaseFragment incomingFragment,
                            View outgoing, View incoming) {
        int direction = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? -1 : 1;
        float distance = Math.max(1, getWidth());
        incoming.setTranslationX(-direction * distance * 0.035f);
        incoming.setAlpha(0.96f);
        outgoing.setVisibility(VISIBLE);
        outgoing.bringToFront();
        transitionInProgress = true;

        ObjectAnimator outgoingX = ObjectAnimator.ofFloat(outgoing, View.TRANSLATION_X,
            direction * distance * 0.10f);
        ObjectAnimator outgoingAlpha = ObjectAnimator.ofFloat(outgoing, View.ALPHA, 0.94f);
        ObjectAnimator incomingX = ObjectAnimator.ofFloat(incoming, View.TRANSLATION_X, 0.0f);
        ObjectAnimator incomingAlpha = ObjectAnimator.ofFloat(incoming, View.ALPHA, 1.0f);
        AnimatorSet set = new AnimatorSet();
        transitionAnimator = set;
        set.playTogether(outgoingX, outgoingAlpha, incomingX, incomingAlpha);
        set.setDuration(200L);
        set.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                transitionInProgress = false;
                transitionAnimator = null;
                if (!fragmentStack.isEmpty() && getCurrentFragment() == outgoingFragment) {
                    removeTopImmediately();
                }
                incoming.setTranslationX(0.0f);
                incoming.setAlpha(1.0f);
                incoming.setVisibility(VISIBLE);
                if (hostResumed) incomingFragment.performResume();
            }
        });
        set.start();
    }

    private void removeTopImmediately() {
        if (fragmentStack.size() <= 1) return;
        BaseFragment top = fragmentStack.remove(fragmentStack.size() - 1);
        top.performDestroy();
    }

    private void finishTransition() {
        if (transitionAnimator != null) {
            AnimatorSet running = transitionAnimator;
            transitionAnimator = null;
            running.cancel();
            transitionInProgress = false;
        }
    }

    @Override
    public boolean onBackPressed() {
        BaseFragment current = getCurrentFragment();
        if (current != null && current.onBackPressed()) return true;
        return closeLastFragment(true);
    }

    @Override
    public BaseFragment getCurrentFragment() {
        return fragmentStack.isEmpty() ? null : fragmentStack.get(fragmentStack.size() - 1);
    }

    @Override
    public List<BaseFragment> getFragmentStack() {
        return Collections.unmodifiableList(new ArrayList<>(fragmentStack));
    }

    public int getFragmentStackSize() {
        return fragmentStack.size();
    }

    public boolean isTransitionInProgress() {
        return transitionInProgress;
    }

    public void refreshTheme() {
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        for (BaseFragment fragment : fragmentStack) fragment.onThemeChanged();
        invalidate();
    }

    public void clearFragments() {
        finishTransition();
        while (!fragmentStack.isEmpty()) {
            BaseFragment fragment = fragmentStack.remove(fragmentStack.size() - 1);
            fragment.performDestroy();
        }
        removeAllViews();
    }

    public void onHostResume() {
        hostResumed = true;
        BaseFragment current = getCurrentFragment();
        if (current != null) current.performResume();
    }

    public void onHostPause() {
        hostResumed = false;
        BaseFragment current = getCurrentFragment();
        if (current != null) current.performPause();
        finishTransition();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        onHostResume();
    }

    @Override
    protected void onDetachedFromWindow() {
        onHostPause();
        super.onDetachedFromWindow();
    }
}
