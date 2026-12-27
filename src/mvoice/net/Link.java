package mvoice.net;

import java.util.List;
import java.util.Set;

/** Связь с игроками в обход хоста. */
public interface Link {
    void send(byte[] audio);

    void stop();

    /** Ники на сервере: голос тех, кого на нём нет, не принимаем. */
    void setOnline(Set<String> names);

    /** Сервер может переименовать игрока, остальные должны узнать новый ник. */
    void setName(String name);

    /** Ники тех, кто не должен нас слышать. */
    void setBlocked(Set<String> names);

    String nameOf(String key);

    int connected();

    /** Ники тех, с кем не удалось соединиться. */
    List<String> unreachable();

    /** Голос сейчас идёт через посредника, нужны редкие пакеты. */
    boolean relayed();

    /** Серверы-посредники недоступны. */
    boolean offline();
}
