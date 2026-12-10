package ru.itmo.nerc.vcb.bot.chat.task.utils;

import java.util.List;
import java.util.regex.Pattern;
import ru.itmo.nerc.vcb.bot.chat.ex.CommandProcessingException;
import ru.itmo.nerc.vcb.bot.chat.task.TaskContext;

/** A durable publication revision prevents an old button from reversing a later decision. */
public final class TaskCallbacks {
    private static final Pattern ARGUMENT = Pattern.compile("id ([0-9]+)(?:; v ([0-9a-z]+))?(?:; answer ([0-9]+))?");
    private static final List<String> ANSWERS = List.of(TaskContext.STATE_CHECK_OK, TaskContext.STATE_CHECK_IN_PROCESS, TaskContext.STATE_CHECK_FAILED, TaskContext.STATE_IN_PROCESS, TaskContext.STATE_DONE);

    private TaskCallbacks() {
    }

    public static boolean guarded(String command) {
        return List.of("/activationtask", "/finallizationtask", "/cancellationtask", "/answertask").contains(command);
    }

    public static String data(String command, TaskContext task, String answer) {
        String suffix = answer == null ? "" : "; answer " + ANSWERS.indexOf(answer);
        return command + " id " + Long.toString(task.getId()) + "; v " + Long.toString(task.getCallbackRevision(), 36) + suffix;
    }

    public static long taskId(String argument) throws CommandProcessingException {
        var match = Pattern.compile("^id ([0-9]+)(?:;.*)?$").matcher(argument);
        try {
            if (match.matches()) return Long.parseLong(match.group(1));
        } catch (NumberFormatException ignored) {
        }
        throw new CommandProcessingException("Кнопка больше не поддерживается. Откройте актуальную карточку.");
    }

    public static String checkedArgument(TaskContext task, String argument, boolean answer) throws CommandProcessingException {
        var match = ARGUMENT.matcher(argument);
        try {
            if (match.matches() && match.group(2) != null && Long.parseLong(match.group(2), 36) == task.getCallbackRevision() && Long.parseLong(match.group(1)) == task.getId()) {
                if (!answer && match.group(3) == null) return "id " + task.getId();
                if (answer && match.group(3) != null) {
                    int choice = Integer.parseInt(match.group(3));
                    if (choice >= 0 && choice < ANSWERS.size() && ((choice < 3 && task.isCheck()) || (choice >= 3 && task.isTask())))
                        return "id " + task.getId() + "; answer " + ANSWERS.get(choice);
                }
            }
        } catch (NumberFormatException ignored) {
        }
        throw new CommandProcessingException("Карточка изменилась. Проверьте актуальное состояние и нажмите новую кнопку.");
    }
}
