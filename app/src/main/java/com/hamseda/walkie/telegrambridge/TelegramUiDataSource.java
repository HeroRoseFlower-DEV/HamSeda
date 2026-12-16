package com.hamseda.walkie.telegrambridge;

import android.net.Uri;
import androidx.annotation.Nullable;

import java.util.List;

/**
 * Java-facing boundary between the upstream Telegram Android UI and HamSeda.
 *
 * The UI talks only to these projections and callbacks. Implementations must
 * route operations to HamSeda's offline engine; Telegram MTProto, account,
 * MessagesController and Telegram cloud storage APIs are not part of this API.
 */
public interface TelegramUiDataSource extends AutoCloseable {

    interface Observer<T> {
        void onChanged(T value);
    }

    interface Subscription {
        void cancel();
    }

    interface ActionCallback {
        void onComplete();
        void onError(Throwable error);
    }

    interface SendCallback {
        void onSent(String localMessageId);
        void onError(Throwable error);
    }

    Subscription observeConversations(Observer<List<TelegramUiConversation>> observer);

    Subscription observeLivePeer(Observer<TelegramUiLivePeerState> observer);

    Subscription observeMessages(
        String peerId,
        Observer<List<TelegramUiMessage>> observer
    );

    Subscription observePeerProfile(
        String peerId,
        Observer<TelegramUiPeerProfileState> observer
    );

    Subscription observeUnreadTotal(Observer<Integer> observer);

    Subscription observeOnline(Observer<Boolean> observer);

    Subscription observePeerTyping(Observer<Boolean> observer);

    void setActivePeer(@Nullable String peerId);

    void setTyping(boolean typing);

    void markReadVisible(String peerId, ActionCallback callback);

    void setPinned(String peerId, String messageId, boolean pinned, ActionCallback callback);

    void setStarred(String peerId, String messageId, boolean starred, ActionCallback callback);

    void setReaction(String peerId, String messageId, @Nullable String emoji, ActionCallback callback);

    void deleteMessageLocally(String peerId, String messageId, ActionCallback callback);

    void sendText(
        String peerId,
        String text,
        @Nullable String replyToMessageId,
        SendCallback callback
    );

    void sendAttachment(String peerId, Uri uri, SendCallback callback);

    @Override
    void close();
}
