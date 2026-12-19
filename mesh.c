/*
 * wayp mesh node: every instance is an equal peer over classic
 * Bluetooth RFCOMM. No central server, no manual pairing, no typed
 * addresses: each node continuously scans for nearby Bluetooth
 * devices, opens an RFCOMM connection to any it finds, and floods
 * chat messages to every connected peer. A message carries a random
 * ID and a hop-count (TTL); each node that has not seen that ID
 * before displays it and re-floods it (minus one hop) to every peer
 * except the one it arrived from, so a message can cross multiple
 * hops to reach a device outside direct Bluetooth range of its
 * sender.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <pthread.h>
#include <time.h>
#include <stdint.h>

#include <bluetooth/bluetooth.h>
#include <bluetooth/rfcomm.h>
#include <bluetooth/hci.h>
#include <bluetooth/hci_lib.h>

#define RFCOMM_CHANNEL 1
#define MAX_PEERS 32
#define MAX_MESSAGE_SIZE 1024
#define SEEN_CACHE_SIZE 256
#define DEFAULT_TTL 5
#define SCAN_INTERVAL_SECONDS 12
#define SEEN_EXPIRY_SECONDS 300
#define FIELD_SEP '\x01'

/* ---- length-prefixed send/recv, same wire format as client.c/server.c ---- */

static int send_all(int sockfd, const void *buf, size_t len)
{
    size_t total_sent = 0;
    const char *ptr = (const char *)buf;

    while (total_sent < len) {
        ssize_t bytes_sent = send(sockfd, ptr + total_sent, len - total_sent, 0);
        if (bytes_sent <= 0) return -1;
        total_sent += bytes_sent;
    }
    return 0;
}

static int recv_all(int sockfd, void *buf, size_t len)
{
    size_t total_received = 0;
    char *ptr = (char *)buf;

    while (total_received < len) {
        ssize_t bytes_received = recv(sockfd, ptr + total_received, len - total_received, 0);
        if (bytes_received == 0) return 1;
        if (bytes_received < 0) return -1;
        total_received += bytes_received;
    }
    return 0;
}

static int send_message(int sockfd, const char *message)
{
    uint32_t message_length = (uint32_t)strlen(message);
    uint32_t network_length = htonl(message_length);

    if (send_all(sockfd, &network_length, sizeof(network_length)) == -1) return -1;
    if (send_all(sockfd, message, message_length) == -1) return -1;
    return 0;
}

static int recv_message(int sockfd, char *buffer, size_t buffer_size)
{
    uint32_t network_length;
    int result = recv_all(sockfd, &network_length, sizeof(network_length));
    if (result != 0) return result;

    uint32_t message_length = ntohl(network_length);
    if (message_length >= buffer_size || message_length > MAX_MESSAGE_SIZE) return -1;

    result = recv_all(sockfd, buffer, message_length);
    if (result != 0) return result;

    buffer[message_length] = '\0';
    return 0;
}

/* ---- peer table ---- */

typedef struct {
    int socket;
    bdaddr_t addr;
    int active;
} Peer;

/* Matches client.c's prompt exactly. */
#define PROMPT "> \033[2mType your message...\033[0m\r> "

static Peer peers[MAX_PEERS];
static pthread_mutex_t peers_mutex = PTHREAD_MUTEX_INITIALIZER;
static bdaddr_t my_addr;
static char my_nickname[64];

static int peer_count(void)
{
    int count = 0;
    pthread_mutex_lock(&peers_mutex);
    for (int i = 0; i < MAX_PEERS; i++) if (peers[i].active) count++;
    pthread_mutex_unlock(&peers_mutex);
    return count;
}

static int has_peer(const bdaddr_t *addr)
{
    int found = 0;
    pthread_mutex_lock(&peers_mutex);
    for (int i = 0; i < MAX_PEERS; i++) {
        if (peers[i].active && bacmp(&peers[i].addr, addr) == 0) {
            found = 1;
            break;
        }
    }
    pthread_mutex_unlock(&peers_mutex);
    return found;
}

static int add_peer(int socket, const bdaddr_t *addr)
{
    int slot = -1;
    pthread_mutex_lock(&peers_mutex);
    for (int i = 0; i < MAX_PEERS; i++) {
        if (!peers[i].active) {
            peers[i].active = 1;
            peers[i].socket = socket;
            peers[i].addr = *addr;
            slot = i;
            break;
        }
    }
    pthread_mutex_unlock(&peers_mutex);
    return slot;
}

static void remove_peer(int socket)
{
    pthread_mutex_lock(&peers_mutex);
    for (int i = 0; i < MAX_PEERS; i++) {
        if (peers[i].active && peers[i].socket == socket) {
            peers[i].active = 0;
            close(peers[i].socket);
            break;
        }
    }
    pthread_mutex_unlock(&peers_mutex);
}

/* Looks up a peer's Bluetooth address by its socket, formatted as text. */
static void get_peer_addr_str(int socket, char *out_addr_str)
{
    strcpy(out_addr_str, "unknown");
    pthread_mutex_lock(&peers_mutex);
    for (int i = 0; i < MAX_PEERS; i++) {
        if (peers[i].active && peers[i].socket == socket) {
            ba2str(&peers[i].addr, out_addr_str);
            break;
        }
    }
    pthread_mutex_unlock(&peers_mutex);
}

static void flood_to_peers(const char *packet, int exclude_socket)
{
    pthread_mutex_lock(&peers_mutex);
    for (int i = 0; i < MAX_PEERS; i++) {
        if (peers[i].active && peers[i].socket != exclude_socket) {
            send_message(peers[i].socket, packet);
        }
    }
    pthread_mutex_unlock(&peers_mutex);
}

/* ---- duplicate-message suppression, so flooding doesn't loop forever ---- */

typedef struct {
    char id[33];
    time_t seen_at;
} SeenEntry;

static SeenEntry seen_cache[SEEN_CACHE_SIZE];
static int seen_cache_pos = 0;
static pthread_mutex_t seen_mutex = PTHREAD_MUTEX_INITIALIZER;

static void generate_id(char *out_hex33)
{
    unsigned char raw[16];
    FILE *f = fopen("/dev/urandom", "rb");
    if (f) {
        fread(raw, 1, sizeof(raw), f);
        fclose(f);
    } else {
        for (size_t i = 0; i < sizeof(raw); i++) raw[i] = (unsigned char)rand();
    }
    for (int i = 0; i < 16; i++) sprintf(out_hex33 + i * 2, "%02x", raw[i]);
    out_hex33[32] = '\0';
}

/* Returns 1 if this id was already seen recently (so the caller should
   drop it), 0 if it is new (and it is recorded as seen). */
static int mark_and_check_seen(const char *id)
{
    pthread_mutex_lock(&seen_mutex);
    time_t now = time(NULL);

    for (int i = 0; i < SEEN_CACHE_SIZE; i++) {
        if (seen_cache[i].id[0] != '\0' &&
            strcmp(seen_cache[i].id, id) == 0 &&
            difftime(now, seen_cache[i].seen_at) < SEEN_EXPIRY_SECONDS) {
            pthread_mutex_unlock(&seen_mutex);
            return 1;
        }
    }

    strncpy(seen_cache[seen_cache_pos].id, id, sizeof(seen_cache[seen_cache_pos].id) - 1);
    seen_cache[seen_cache_pos].seen_at = now;
    seen_cache_pos = (seen_cache_pos + 1) % SEEN_CACHE_SIZE;

    pthread_mutex_unlock(&seen_mutex);
    return 0;
}

/* ---- packet format: "<32 hex id>\x01<ttl>\x01<nickname>\x01<text>" ---- */

static int build_packet(char *out, size_t out_size, const char *id, int ttl,
                         const char *nickname, const char *text)
{
    return snprintf(out, out_size, "%s%c%d%c%s%c%s",
                     id, FIELD_SEP, ttl, FIELD_SEP, nickname, FIELD_SEP, text);
}

static int parse_packet(char *packet, char **id, int *ttl, char **nickname, char **text)
{
    char *p1 = strchr(packet, FIELD_SEP);
    if (!p1) return -1;
    *p1 = '\0';

    char *p2 = strchr(p1 + 1, FIELD_SEP);
    if (!p2) return -1;
    *p2 = '\0';

    char *p3 = strchr(p2 + 1, FIELD_SEP);
    if (!p3) return -1;
    *p3 = '\0';

    *id = packet;
    *ttl = atoi(p1 + 1);
    *nickname = p2 + 1;
    *text = p3 + 1;
    return 0;
}

/* ---- per-peer receive loop ---- */

static void *peer_receive_loop(void *arg)
{
    int sockfd = *(int *)arg;
    free(arg);

    char buffer[MAX_MESSAGE_SIZE + 1];

    while (1) {
        int result = recv_message(sockfd, buffer, sizeof(buffer));
        if (result != 0) break;

        char *id, *nickname, *text;
        int ttl;
        char parse_buf[MAX_MESSAGE_SIZE + 1];
        strncpy(parse_buf, buffer, sizeof(parse_buf) - 1);
        parse_buf[sizeof(parse_buf) - 1] = '\0';

        if (parse_packet(parse_buf, &id, &ttl, &nickname, &text) != 0) {
            continue; /* malformed packet, ignore */
        }

        if (mark_and_check_seen(id)) {
            continue; /* already seen this message, drop it */
        }

        printf("\r\033[2K%s: %s\n" PROMPT, nickname, text);
        fflush(stdout);

        if (ttl > 1) {
            char packet[MAX_MESSAGE_SIZE + 1];
            build_packet(packet, sizeof(packet), id, ttl - 1, nickname, text);
            flood_to_peers(packet, sockfd);
        }
    }

    char addr_str[18];
    get_peer_addr_str(sockfd, addr_str);
    remove_peer(sockfd);
    printf("\r\033[2K[WAYP] %s left the chat. (%d peer(s) left)\n" PROMPT, addr_str, peer_count());
    fflush(stdout);
    return NULL;
}

/* ---- listener: accept incoming peer connections ---- */

static int create_bluetooth_listener(void)
{
    int server_fd = socket(AF_BLUETOOTH, SOCK_STREAM, BTPROTO_RFCOMM);
    if (server_fd == -1) {
        perror("bluetooth socket");
        return -1;
    }

    struct sockaddr_rc local_addr;
    memset(&local_addr, 0, sizeof(local_addr));
    local_addr.rc_family = AF_BLUETOOTH;
    local_addr.rc_bdaddr = *BDADDR_ANY;
    local_addr.rc_channel = RFCOMM_CHANNEL;

    if (bind(server_fd, (struct sockaddr *)&local_addr, sizeof(local_addr)) < 0) {
        perror("bluetooth bind");
        close(server_fd);
        return -1;
    }

    if (listen(server_fd, 5) == -1) {
        perror("bluetooth listen");
        close(server_fd);
        return -1;
    }

    return server_fd;
}

static void *accept_loop(void *arg)
{
    int listener_fd = *(int *)arg;

    while (1) {
        struct sockaddr_rc remote_addr;
        socklen_t addr_len = sizeof(remote_addr);

        int client_fd = accept(listener_fd, (struct sockaddr *)&remote_addr, &addr_len);
        if (client_fd == -1) {
            perror("accept");
            continue;
        }

        if (has_peer(&remote_addr.rc_bdaddr)) {
            close(client_fd); /* already connected to this device the other way */
            continue;
        }

        if (add_peer(client_fd, &remote_addr.rc_bdaddr) == -1) {
            close(client_fd); /* peer table full */
            continue;
        }

        char addr_str[18];
        ba2str(&remote_addr.rc_bdaddr, addr_str);
        printf("\r\033[2K[WAYP] %s joined the chat. (%d peer(s) now)\n" PROMPT, addr_str, peer_count());
        fflush(stdout);

        int *socket_arg = malloc(sizeof(int));
        *socket_arg = client_fd;

        pthread_t thread;
        pthread_create(&thread, NULL, peer_receive_loop, socket_arg);
        pthread_detach(thread);
    }

    return NULL;
}

/* ---- discovery: periodically scan for nearby devices and connect to new ones ---- */

static void try_connect(const bdaddr_t *addr)
{
    if (bacmp(addr, &my_addr) == 0) return; /* that's us */
    if (has_peer(addr)) return;             /* already connected */

    int sockfd = socket(AF_BLUETOOTH, SOCK_STREAM, BTPROTO_RFCOMM);
    if (sockfd == -1) return;

    struct sockaddr_rc remote_addr;
    memset(&remote_addr, 0, sizeof(remote_addr));
    remote_addr.rc_family = AF_BLUETOOTH;
    remote_addr.rc_bdaddr = *addr;
    remote_addr.rc_channel = RFCOMM_CHANNEL;

    if (connect(sockfd, (struct sockaddr *)&remote_addr, sizeof(remote_addr)) != 0) {
        close(sockfd); /* not a wayp node, or out of range: ignore silently */
        return;
    }

    if (has_peer(addr) || add_peer(sockfd, addr) == -1) {
        close(sockfd);
        return;
    }

    char addr_str[18];
    ba2str(addr, addr_str);
    printf("\r\033[2K[WAYP] %s joined the chat. (%d peer(s) now)\n" PROMPT, addr_str, peer_count());
    fflush(stdout);

    int *socket_arg = malloc(sizeof(int));
    *socket_arg = sockfd;

    pthread_t thread;
    pthread_create(&thread, NULL, peer_receive_loop, socket_arg);
    pthread_detach(thread);
}

static void *discovery_loop(void *arg)
{
    (void)arg;

    int dev_id = hci_get_route(NULL);
    if (dev_id < 0) {
        printf("[WAYP] No local Bluetooth adapter found; discovery disabled.\n");
        return NULL;
    }
    hci_devba(dev_id, &my_addr);

    while (1) {
        int hci_sock = hci_open_dev(dev_id);
        if (hci_sock >= 0) {
            inquiry_info *devices = calloc(32, sizeof(inquiry_info));
            int num_found = hci_inquiry(dev_id, 8, 32, NULL, &devices, IREQ_CACHE_FLUSH);

            for (int i = 0; i < num_found; i++) {
                try_connect(&devices[i].bdaddr);
            }

            free(devices);
            close(hci_sock);
        }

        sleep(SCAN_INTERVAL_SECONDS);
    }

    return NULL;
}

/* ---- main: read stdin, flood each line as a new message ---- */

int main(void)
{
    srand((unsigned int)time(NULL));

    printf("Enter username : ");
    fflush(stdout);
    if (fgets(my_nickname, sizeof(my_nickname), stdin) == NULL) return 1;
    my_nickname[strcspn(my_nickname, "\r\n")] = '\0';
    if (my_nickname[0] == '\0') strcpy(my_nickname, "anon");
    printf("Welcome, %s!\n", my_nickname);

    int listener_fd = create_bluetooth_listener();
    if (listener_fd == -1) {
        printf("Could not start Bluetooth listener. Is Bluetooth on?\n");
        return 1;
    }

    printf("[WAYP] Listening for peers on RFCOMM channel %d...\n", RFCOMM_CHANNEL);
    printf("[WAYP] Scanning for nearby wayp nodes every %d seconds...\n", SCAN_INTERVAL_SECONDS);

    pthread_t accept_thread, discovery_thread;
    pthread_create(&accept_thread, NULL, accept_loop, &listener_fd);
    pthread_detach(accept_thread);
    pthread_create(&discovery_thread, NULL, discovery_loop, NULL);
    pthread_detach(discovery_thread);

    char line[MAX_MESSAGE_SIZE - 128];
    while (1) {
        printf(PROMPT);
        fflush(stdout);
        if (fgets(line, sizeof(line), stdin) == NULL) break;

        printf("\033[A\033[2K\r");
        fflush(stdout);

        line[strcspn(line, "\r\n")] = '\0';
        if (line[0] == '\0') continue;

        printf("You: %s\n", line);
        fflush(stdout);

        char id[33];
        generate_id(id);
        mark_and_check_seen(id); /* so our own flood doesn't bounce back to us */

        char packet[MAX_MESSAGE_SIZE + 1];
        build_packet(packet, sizeof(packet), id, DEFAULT_TTL, my_nickname, line);
        flood_to_peers(packet, -1);
    }

    return 0;
}
