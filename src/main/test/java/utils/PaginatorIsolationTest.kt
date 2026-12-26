package utils

import com.bot.commands.slash.subscriptions.MySubscriptionsSlashCommand
import com.bot.commands.slash.subscriptions.SubscriptionsSlashCommand
import com.bot.commands.slash.voice.ListPlaylistsSlashCommand
import com.bot.commands.slash.voice.ListTracksSlashCommand
import com.bot.commands.traditional.alias.AliasesCommand
import com.bot.commands.traditional.general.GamesCommand
import com.bot.commands.traditional.general.PermissionsCommand
import com.bot.commands.traditional.rss.ListSubscriptionsCommand
import com.bot.commands.traditional.rss.SubscriptionsCommand
import com.bot.commands.traditional.scheduled.GetScheduledCommand
import com.bot.commands.traditional.voice.ListTracksCommand
import com.bot.commands.traditional.voice.SearchCommand
import com.jagrosh.jdautilities.commons.waiter.EventWaiter
import com.jagrosh.jdautilities.menu.ButtonEmbedPaginator
import com.jagrosh.jdautilities.menu.Menu
import com.jagrosh.jdautilities.menu.OrderedMenu
import com.jagrosh.jdautilities.menu.Paginator
import net.dv8tion.jda.api.EmbedBuilder
import net.dv8tion.jda.api.entities.MessageEmbed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.util.concurrent.TimeUnit

class PaginatorIsolationTest {

    @Test
    fun testCommandsHaveNoSharedMutableMenuBuilderFields() {
        val commandClasses = listOf(
            SubscriptionsSlashCommand::class.java,
            MySubscriptionsSlashCommand::class.java,
            ListPlaylistsSlashCommand::class.java,
            ListTracksSlashCommand::class.java,
            SubscriptionsCommand::class.java,
            ListSubscriptionsCommand::class.java,
            GetScheduledCommand::class.java,
            ListTracksCommand::class.java,
            AliasesCommand::class.java,
            GamesCommand::class.java,
            PermissionsCommand::class.java,
            SearchCommand::class.java
        )

        val forbiddenTypes = listOf(
            Paginator.Builder::class.java,
            ButtonEmbedPaginator.Builder::class.java,
            OrderedMenu.Builder::class.java,
            Menu.Builder::class.java
        )

        val violations = mutableListOf<String>()
        for (clazz in commandClasses) {
            for (field in clazz.declaredFields) {
                if (forbiddenTypes.any { it.isAssignableFrom(field.type) }) {
                    violations.add("${clazz.simpleName}.${field.name}: ${field.type.name}")
                }
            }
        }

        assertTrue(
            "Commands must not hold Menu.Builder fields: $violations",
            violations.isEmpty()
        )
    }

    @Test
    fun testFreshButtonEmbedPaginatorBuildersDoNotShareItemsList() {
        val waiter = mock(EventWaiter::class.java)
        val firstEmbed = EmbedBuilder().setTitle("First").build()
        val secondEmbed = EmbedBuilder().setTitle("Second").build()

        val builder1 = ButtonEmbedPaginator.Builder()
            .setEventWaiter(waiter)
            .setTimeout(1, TimeUnit.MINUTES)
            .setItems(firstEmbed)
            .setText("First paginator")
        val paginator1 = builder1.build()

        val builder2 = ButtonEmbedPaginator.Builder()
            .setEventWaiter(waiter)
            .setTimeout(1, TimeUnit.MINUTES)
            .setItems(secondEmbed)
            .setText("Second paginator")
        val paginator2 = builder2.build()

        val embedsField = ButtonEmbedPaginator::class.java.getDeclaredField("embeds").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val items1 = embedsField.get(paginator1) as List<MessageEmbed>
        @Suppress("UNCHECKED_CAST")
        val items2 = embedsField.get(paginator2) as List<MessageEmbed>

        assertNotSame("Fresh builders must produce independent backing lists", items1, items2)
        assertEquals(listOf(firstEmbed), items1)
        assertEquals(listOf(secondEmbed), items2)

        builder2.clearItems()
        assertEquals("Modifying second builder must not mutate first paginator", listOf(firstEmbed), items1)
        assertTrue(items2.isEmpty())
    }

    @Test
    fun testFreshPaginatorBuildersDoNotShareItemsList() {
        val waiter = mock(EventWaiter::class.java)

        val builder1 = Paginator.Builder()
            .setEventWaiter(waiter)
            .setTimeout(30, TimeUnit.SECONDS)
            .setItems("alpha", "beta")
            .setText("First paginator")
        val paginator1 = builder1.build()

        val builder2 = Paginator.Builder()
            .setEventWaiter(waiter)
            .setTimeout(30, TimeUnit.SECONDS)
            .setItems("gamma")
            .setText("Second paginator")
        val paginator2 = builder2.build()

        val stringsField = Paginator::class.java.getDeclaredField("strings").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val items1 = stringsField.get(paginator1) as List<String>
        @Suppress("UNCHECKED_CAST")
        val items2 = stringsField.get(paginator2) as List<String>

        assertNotSame("Fresh builders must produce independent backing lists", items1, items2)
        assertEquals(listOf("alpha", "beta"), items1)
        assertEquals(listOf("gamma"), items2)

        builder2.setItems("delta")
        assertEquals("Modifying second builder must not mutate first paginator", listOf("alpha", "beta"), items1)
        assertEquals(listOf("delta"), items2)
    }
}
