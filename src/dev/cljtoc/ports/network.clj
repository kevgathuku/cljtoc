(ns dev.cljtoc.ports.network
  "Network port protocol for peer communication effects.

   This protocol defines the contract for all network I/O operations
   needed by the download orchestration layer. Implementations can be
   swapped for testing (test doubles) or different network backends.

   Every method returns its result directly, by return value, and every
   method blocks until it has one. Nothing here runs work on a pool, so a
   caller that wants two calls in flight has to put them on threads of its
   own -- that choice belongs above this seam, not inside it."
  (:require [clojure.spec.alpha :as s]
            [clojure.spec.gen.alpha :as gen]
            [dev.cljtoc.protocol.peer :as peer]
            [dev.cljtoc.protocol.tracker :as tracker]))

(defn log-fn
  "Return the port's configured log fn (a fn of one message string).
   Both the real NetworkPort and the mock carry their adapter config in
   :config; anything else logs via println. Keeps println side effects
   injectable without changing call shapes."
  [port]
  (get (:config port) :log-fn println))

(s/fdef log-fn
  :args (s/cat :port any?)
  :ret fn?)

(defn log!
  "Log a message through the adapter config. Best-effort by design: a
   throwing logger is swallowed (nil) so observability can never break
   the effect path -- e.g. aborting tracker fallback or crashing a peer
   worker. Mirrors close-peer's swallow precedent."
  [port message]
  (try
    ((log-fn port) message)
    nil
    (catch Exception _ nil)))

;; Excluded from stest/check: side-effecting by design (println default)
;; and dispatches to an injected fn, so generated cases would print noise.
(s/fdef log!
  :args (s/cat :port any? :message string?)
  :ret nil?)

(s/def ::timeout-ms (s/and pos-int? #(<= % Integer/MAX_VALUE)))
(s/def ::connect-timeout-ms ::timeout-ms)
(s/def ::socket-timeout-ms ::timeout-ms)
(s/def ::udp-timeout-ms ::timeout-ms)
(s/def ::http-timeout-ms ::timeout-ms)
(s/def ::udp-retry-base-delay-ms ::timeout-ms)
(s/def ::udp-tracker-budget-ms ::timeout-ms)
;; Attempt counts never reach a Java API, so any positive int retries;
;; only non-positive/non-int is refused.
(s/def ::udp-max-attempts pos-int?)
;; fn? has no generator, so the bare predicate would make the shape
;; un-generatable (s/gen fails at :log-fn); generate println instead,
;; mirroring tracker.clj's with-gen precedent.
(s/def ::log-fn (s/with-gen fn? #(gen/return println)))

(s/def ::peer-port (s/int-in 1 65536))
(s/def ::adapter-config
  (s/keys :opt-un [::connect-timeout-ms ::socket-timeout-ms
                   ::udp-timeout-ms ::http-timeout-ms ::log-fn
                   ::udp-retry-base-delay-ms ::udp-max-attempts
                   ::udp-tracker-budget-ms ::peer-port]))

(def retry-count-opt-keys
  "Adapter config keys holding retry attempt counts (plain positive ints)."
  [:udp-max-attempts])

(def timeout-opt-keys
  "Adapter config keys holding millisecond quantities: socket timeouts,
   the UDP retry base delay, and the per-tracker retry budget."
  [:connect-timeout-ms :socket-timeout-ms :udp-timeout-ms :http-timeout-ms
   :udp-retry-base-delay-ms :udp-tracker-budget-ms])

(defn check-adapter-config
  "Validate adapter opts before any network I/O: present timeouts must be
   positive ints within the Java int range the socket APIs take (zero means
   infinite, so present-but-invalid values throw instead of falling back),
   a present :udp-max-attempts must be a positive int, a present :log-fn
   must be a fn, and a present :randomness-port must satisfy IRandomnessPort.
   Absent keys are fine (historical defaults apply at use). Returns config
   unchanged."
  [config]
  (doseq [timeout-key timeout-opt-keys
          :when (contains? config timeout-key)
          :let [value (get config timeout-key)]]
    (when-not (and (pos-int? value) (<= value Integer/MAX_VALUE))
      (throw (ex-info (str "Invalid network adapter opt " timeout-key
                           ": expected positive int ms within Java int range, got "
                           (pr-str value))
                      {:key timeout-key :value value}))))
  (doseq [count-key retry-count-opt-keys
          :when (contains? config count-key)
          :let [value (get config count-key)]]
    (when-not (pos-int? value)
      (throw (ex-info (str "Invalid network adapter opt " count-key
                           ": expected positive int attempt count, got "
                           (pr-str value))
                      {:key count-key :value value}))))
  (when (contains? config :log-fn)
    (let [log-fn-value (:log-fn config)]
      (when-not (fn? log-fn-value)
        (throw (ex-info (str "Invalid network adapter opt :log-fn"
                             ": expected a fn of one message string, got "
                             (pr-str log-fn-value))
                        {:key :log-fn :value log-fn-value})))))
  (when (contains? config :peer-port)
    (let [value (:peer-port config)]
      (when-not (and (pos-int? value) (<= value 65535))
        (throw (ex-info (str "Invalid network adapter opt :peer-port"
                             ": expected TCP port 1-65535, got "
                             (pr-str value))
                        {:key :peer-port :value value})))))
  config)

(s/fdef check-adapter-config
  :args (s/cat :config map?)
  :ret map?)

(defprotocol INetworkPort
  "Abstraction for network operations needed by download orchestration."

  (connect-peer [this address]
    "Open TCP connection to a peer at the given address.
     Returns {:ok peer-data} or {:error reason :message msg}.")

  (send-message [this peer message]
    "Send a peer wire message to the connected peer.
     Returns {:ok :sent} or {:error reason :message msg}.")

  (receive-message [this peer]
    "Receive the next message from a peer.
     Returns {:ok peer-message} or {:error reason :message msg}.")

  (receive-handshake [this peer]
    "Read a 68-byte peer handshake from the connection.
     Returns {:ok peer-handshake} or {:error reason :message msg}.")

  (close-peer [this peer]
    "Close the connection to a peer gracefully.
     Returns nil.")

  (peer-id [this]
    "Return this port's 20-byte peer-id for tracker announces and the
    peer handshake: minted once from randomness on first use, then
    stable for the port's lifetime, so every announce in one session
    presents the same peer (Transmission parity, torrent-client-clj-0c9.17).
    A new port (a new session) mints a new id. Per ADR-0011 the
    randomness port is the underlying source for the real impl; the
    protocol method here exists so callers do not have to reach into
    the concrete record to find the port."))

(defprotocol ITrackerPort
  "Abstraction for tracker communication operations."

  (announce-to-url [this tracker-url request]
    "Announce to ONE tracker URL and get its peers.
     request is the announce payload (:info-hash :peer-id :port
     :uploaded :downloaded :left, plus optional :event :compact
     :num-want): built once by the caller, reused per URL so a
     coordinator loop can query URLs incrementally and emit
     :tracker-peers as responses land.
     Returns {:ok #{peer-address}} or {:error reason :message msg}.")

  (announce [this torrent-metadata progress]
    "Announce to the tracker and get a list of peers.
     progress is {:downloaded bytes-on-disk :left bytes-remaining}: the
     tracker's leecher accounting depends on it, so a resume must report
     verified bytes rather than zero.
     Returns {:ok #{peer-address}} or {:error reason :message msg}."))
