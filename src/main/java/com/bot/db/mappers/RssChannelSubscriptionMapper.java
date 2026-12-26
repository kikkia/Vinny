package com.bot.db.mappers;

import com.bot.models.RssChannelSubscription;
import com.bot.models.RssProvider;
import com.bot.models.RssSubscription;

import java.sql.ResultSet;
import java.sql.SQLException;

public class RssChannelSubscriptionMapper {
    public static RssChannelSubscription mapToRssSubscription(ResultSet set, RssSubscription subscription) throws SQLException {
        return new RssChannelSubscription(
                set.getInt("id"),
                subscription,
                set.getString("text_channel_id"),
                set.getString("author")
        );
    }

    public static RssChannelSubscription mapJoinedRow(ResultSet set) throws SQLException {
        RssSubscription subscription = new RssSubscription(
                set.getInt("rss_sub_id"),
                set.getString("rss_subject"),
                RssProvider.getProvider(set.getInt("rss_provider")),
                set.getBoolean("rss_nsfw"),
                set.getString("rss_display_name")
        );
        return new RssChannelSubscription(
                set.getInt("channel_sub_id"),
                subscription,
                set.getString("text_channel_id"),
                set.getString("author")
        );
    }
}
