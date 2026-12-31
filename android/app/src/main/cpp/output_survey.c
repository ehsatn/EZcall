// Read-only ALSA control inventory. No PCM streams, gain changes or mixer writes.
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <sound/asound.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

// Control labels travel only over a private pipe to the allowlist parser.
static void label(char *to, const char *from, size_t size) {
    size_t i = 0;
    for (; i < size && from[i]; ++i) {
        const char c = from[i];
        to[i] = ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
                 (c >= '0' && c <= '9')) ? c : '_';
    }
    to[i] = 0;
}

static void inspect(int fd, unsigned card, const struct snd_ctl_elem_id *id) {
    if (id->iface != SNDRV_CTL_ELEM_IFACE_MIXER) return;
    struct snd_ctl_elem_info info = {.id = *id};
    char name[SNDRV_CTL_ELEM_ID_NAME_MAXLEN + 1], selected[65] = "-";
    label(name, (const char *)id->name, sizeof(id->name));
    char state = '?';
    if (!ioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &info) &&
        (info.access & SNDRV_CTL_ELEM_ACCESS_READ) && !(info.access & SNDRV_CTL_ELEM_ACCESS_INACTIVE) &&
        info.count == 1 && (info.type == SNDRV_CTL_ELEM_TYPE_BOOLEAN ||
        info.type == SNDRV_CTL_ELEM_TYPE_ENUMERATED)) {
        struct snd_ctl_elem_value value = {.id = *id};
        if (!ioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &value)) {
            if (info.type == SNDRV_CTL_ELEM_TYPE_BOOLEAN) {
                state = value.value.integer.value[0] ? '1' : '0';
            } else if (value.value.enumerated.item[0] < info.value.enumerated.items) {
                info.value.enumerated.item = value.value.enumerated.item[0];
                if (!ioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &info)) {
                    label(selected, info.value.enumerated.name, sizeof(info.value.enumerated.name));
                    state = 'e';
                }
            }
        }
    }
    printf("m %u %u %s %c %s\n", card, id->numid, name, state, selected);
}

int main(void) {
    alarm(1);
    for (unsigned card = 0; card < 8; ++card) {
        char path[40];
        snprintf(path, sizeof(path), "/dev/snd/controlC%u", card);
        int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
        if (fd < 0) {
            if (errno != ENOENT && errno != ENODEV)
                printf("s %u %s\n", card, errno == EACCES || errno == EPERM ? "denied" : "error");
            continue;
        }
        unsigned offset = 0;
        const char *status = "limit";
        while (offset < 2048) {
            struct snd_ctl_elem_id ids[64];
            struct snd_ctl_elem_list list = {.offset = offset, .space = 64, .pids = ids};
            if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_LIST, &list) || list.used > 64) {
                status = "error";
                break;
            }
            for (unsigned i = 0; i < list.used; ++i) inspect(fd, card, &ids[i]);
            offset += list.used;
            if (!list.used || offset >= list.count) {
                status = "ok";
                break;
            }
        }
        close(fd);
        printf("s %u %s\n", card, status);
    }
    puts("done");
    return 0;
}
