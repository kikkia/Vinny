package commands;

import com.bot.commands.traditional.general.SayCommand;
import com.bot.commands.traditional.nsfw.Rule34Command;
import com.bot.utils.ConstantStrings;
import com.bot.utils.R34Utils;
import com.bot.utils.ScheduledCommandUtils;
import com.jagrosh.jdautilities.command.CommandEvent;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.lang.reflect.Method;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ScheduledWebhookFallbackTest {

    private static TextChannel mockChannel(boolean hasWebhookPerm, boolean canTalk) {
        TextChannel channel = mock(TextChannel.class);
        Guild guild = mock(Guild.class);
        SelfMember selfMember = mock(SelfMember.class);

        when(channel.getGuild()).thenReturn(guild);
        when(guild.getSelfMember()).thenReturn(selfMember);
        when(selfMember.hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MANAGE_WEBHOOKS))
                .thenReturn(hasWebhookPerm);
        when(channel.canTalk()).thenReturn(canTalk);
        return channel;
    }

    private static MessageChannelUnion mockScheduledEvent(CommandEvent event, TextChannel textChannel, String args) {
        Message message = mock(Message.class);
        MessageChannelUnion union = mock(MessageChannelUnion.class);

        when(event.getMessage()).thenReturn(message);
        when(message.getNonce()).thenReturn(ConstantStrings.SCHEDULED_FLAG);
        when(event.getTextChannel()).thenReturn(textChannel);
        when(event.getChannel()).thenReturn(union);
        when(event.getArgs()).thenReturn(args);
        return union;
    }

    private static void invokeExecuteCommand(Object command, CommandEvent event) throws Exception {
        Method method = command.getClass().getDeclaredMethod("executeCommand", CommandEvent.class);
        method.setAccessible(true);
        method.invoke(command, event);
    }

    @Test
    public void testCanDeliverToChannelTruthTable() {
        assertFalse(ScheduledCommandUtils.canDeliverToChannel(null));
        assertFalse(ScheduledCommandUtils.canDeliverToChannel(mockChannel(false, false)));
        assertTrue(ScheduledCommandUtils.canDeliverToChannel(mockChannel(true, false)));
        assertTrue(ScheduledCommandUtils.canDeliverToChannel(mockChannel(false, true)));
        assertTrue(ScheduledCommandUtils.canDeliverToChannel(mockChannel(true, true)));
    }

    @Test
    public void testRule34CommandFallsBackToNormalMessageWhenMissingManageWebhooksAndCanTalk() throws Exception {
        TextChannel channel = mockChannel(false, true);
        CommandEvent event = mock(CommandEvent.class);
        MessageChannelUnion union = mockScheduledEvent(event, channel, "safe_tag");
        MessageCreateAction msgAction = mock(MessageCreateAction.class);
        when(union.sendMessage("https://example.com/image.png")).thenReturn(msgAction);

        Rule34Command command = mock(Rule34Command.class, CALLS_REAL_METHODS);
        try (MockedStatic<R34Utils> r34Static = mockStatic(R34Utils.class)) {
            r34Static.when(() -> R34Utils.getPostForSearch("safe_tag"))
                    .thenReturn("https://example.com/image.png");

            invokeExecuteCommand(command, event);

            verify(union).sendMessage("https://example.com/image.png");
            verify(msgAction).queue();
            verify(event, never()).replyWarning(ConstantStrings.SCHEDULED_WEBHOOK_FAIL);
        }
    }

    @Test
    public void testRule34CommandSkipsHttpWhenScheduledAndCannotDeliver() throws Exception {
        TextChannel channel = mockChannel(false, false);
        CommandEvent event = mock(CommandEvent.class);
        MessageChannelUnion union = mockScheduledEvent(event, channel, "safe_tag");

        Rule34Command command = mock(Rule34Command.class, CALLS_REAL_METHODS);
        try (MockedStatic<R34Utils> r34Static = mockStatic(R34Utils.class)) {
            invokeExecuteCommand(command, event);

            r34Static.verify(() -> R34Utils.getPostForSearch("safe_tag"), never());
            verify(union, never()).sendMessage("https://example.com/image.png");
            verify(event, never()).replyWarning(ConstantStrings.SCHEDULED_WEBHOOK_FAIL);
        }
    }

    @Test
    public void testSayCommandFallbackAndSilentSkip() throws Exception {
        // canTalk == true -> replies normally without webhook warning
        TextChannel talkableChannel = mockChannel(false, true);
        CommandEvent talkEvent = mock(CommandEvent.class);
        mockScheduledEvent(talkEvent, talkableChannel, "hello world");
        SayCommand sayCommand = mock(SayCommand.class, CALLS_REAL_METHODS);

        invokeExecuteCommand(sayCommand, talkEvent);
        verify(talkEvent).reply("hello world ");
        verify(talkEvent, never()).replyWarning(ConstantStrings.SCHEDULED_WEBHOOK_FAIL);

        // canTalk == false -> does nothing
        TextChannel mutedChannel = mockChannel(false, false);
        CommandEvent mutedEvent = mock(CommandEvent.class);
        mockScheduledEvent(mutedEvent, mutedChannel, "hello world");

        invokeExecuteCommand(sayCommand, mutedEvent);
        verify(mutedEvent, never()).reply("hello world ");
        verify(mutedEvent, never()).replyWarning(ConstantStrings.SCHEDULED_WEBHOOK_FAIL);
    }
}
