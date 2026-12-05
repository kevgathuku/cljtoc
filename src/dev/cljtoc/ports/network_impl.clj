(ns dev.cljtoc.ports.network-impl
  "Real network I/O implementation for download orchestration.

   Provides functions for TCP peer connections and tracker communication."
  (:require [clojure.string :as str]
            [clojure.spec.alpha :as s]
            [dev.cljtoc.domain.peer-address :as peer-address]
            [dev.cljtoc.ports.network :as network]
            [dev.cljtoc.ports.randomness :as randomness]
            [dev.cljtoc.ports.randomness-impl :as randomness-impl]
            [dev.cljtoc.protocol.peer :as peer]
            [dev.cljtoc.protocol.tracker :as tracker]
            [dev.cljtoc.utils :as utils])
  (:import [java.net DatagramPacket DatagramSocket InetSocketAddress Socket
            HttpURLConnection SocketTimeoutException URI URL]
           [java.io ByteArrayOutputStream InputStream]))

;; Byte arrays flow through socket reads and tracker datagrams here; fail the
;; compile on reflective calls so boxing never hides in the hot path.
(set! *warn-on-reflection* true)

(def ^:private default-timeouts
  "Historical socket timeout literals, now overridable via create opts:
   :connect-timeout-ms, :socket-timeout-ms, :udp-timeout-ms,
   :http-timeout-ms, plus the UDP retry knobs :udp-max-attempts,
   :udp-retry-base-delay-ms, and :udp-tracker-budget-ms (BEP 15 backoff,
   see backoff-delay-ms; overall per-tracker wait cap, see try-udp-step)."
  {:connect-timeout-ms 5000
   :socket-timeout-ms 10000
   :udp-timeout-ms 5000
   :http-timeout-ms 10000
   :udp-max-attempts 3
   :udp-retry-base-delay-ms 15000
   :udp-tracker-budget-ms 60000})

(defn- timeout-ms
  "Read a timeout from the adapter config, falling back to the default."
  [network timeout-key]
  (get (:config network) timeout-key (get default-timeouts timeout-key)))

(defn- backoff-delay-ms
  "BEP 15 retry delay: base-ms * 2^retry-index for the nth retry
   (retry-index 0 is the wait before the second attempt). Exact bigint
   math saturates at Long/MAX_VALUE, so astronomical shifts never wrap
   negative into Thread/sleep. Kept separate from
   tracker/calculate-exponential-backoff: that one is the fixed 1s-base
   re-announce schedule (pending #22 policy); this one parameterizes the
   base per the adapter config for UDP transport retries."
  [base-ms retry-index]
  ;; 2^63 already exceeds Long/MAX_VALUE for any base >= 1, so indices
  ;; past 62 saturate without shifting (a long shift by 63 would wrap).
  (if (>= retry-index 63)
    Long/MAX_VALUE
    (long (min (* (bigint base-ms) (bigint (bit-shift-left 1 retry-index)))
               Long/MAX_VALUE))))

(s/fdef backoff-delay-ms
  :args (s/cat :base-ms pos-int? :retry-index nat-int?)
  :ret (s/and integer? pos?)
  :fn #(<= (:ret %) Long/MAX_VALUE))

(defn- log!
  "Private delegate for network/log!: the network alias is shadowed by
   the port arg inside every method body, so call sites use this."
  [port message]
  (network/log! port message))

;; The protocol method `peer-id` lives directly on the record below; the
;; private `generate-peer-id` helper used in slice 3 was inlined now that
;; the protocol exposes a peer-id method (PR #74 review).

(defn- read-fully
  "Read exactly n bytes from an InputStream. Returns byte array or throws on EOF."
  [^InputStream in n]
  (let [buf (byte-array n)]
    (loop [offset 0]
      (if (= offset n)
        buf
        (let [read-count (.read in buf offset (- n offset))]
          (if (= read-count -1)
            (throw (java.io.EOFException. (str "EOF after " offset " of " n " bytes")))
            (recur (+ offset read-count))))))))

(defn- make-http-request
  "Make HTTP GET request and return response body as byte array."
  [url-str timeout-ms]
  (let [conn (.openConnection (URL. url-str))
        ^HttpURLConnection httpConn conn]
    (.setRequestMethod httpConn "GET")
    (.setConnectTimeout httpConn timeout-ms)
    (.setReadTimeout httpConn timeout-ms)
    (.setRequestProperty httpConn "User-Agent" "cljtoc/0.1.0")
    (.connect httpConn)
    (let [response-code (.getResponseCode httpConn)]
      (if (= 200 response-code)
        (let [stream (.getInputStream httpConn)
              baos (ByteArrayOutputStream.)
              buffer (byte-array 4096)]
          (loop []
            (let [len (.read stream buffer)]
              (when (pos? len)
                (.write baos buffer 0 len)
                (recur))))
          (.close stream)
          {:ok (.toByteArray baos)})
        {:error (str "HTTP " response-code)}))))

(defn- udp-send!
  "Send one UDP datagram. Returns nil or throws. Split from the receive
   half so an attempt sends once yet keeps receiving past strays."
  [^DatagramSocket socket ^bytes send-data ^InetSocketAddress addr]
  (.send socket (DatagramPacket. send-data (alength send-data) addr))
  nil)

(defn- udp-receive
  "Wait up to wait-ms for one UDP datagram. Returns the bytes or throws,
   including SocketTimeoutException when nothing arrives in time."
  [^DatagramSocket socket wait-ms]
  (.setSoTimeout socket (int wait-ms))
  (let [recv-buf (byte-array 65536)
        recv-pkt (DatagramPacket. recv-buf (alength recv-buf))]
    (.receive socket recv-pkt)
    (java.util.Arrays/copyOf recv-buf (.getLength recv-pkt))))

(def ^:private stray-response-errors
  "Parse errors that mark a live-but-foreign datagram: a late duplicate
   or a stranger's reply. Anything else (short reads, bad action codes,
   broken peers) fails the attempt at once -- a tracker answering
   garbage will not improve within the wait."
  #{:txn-mismatch :action-mismatch})

(defn- tracker-peer->address
  "Render a tracker {:ip :port} peer map as a canonical address string.
   IPv6 hosts are bracketed so the port survives parsing downstream."
  [{:keys [ip port]}]
  (peer-address/format-address {:host ip :port port}))

(defn- sleep-retry-delay!
  "Sleep delay-ms between UDP attempts. Returns true when the full delay
   elapsed, false when interrupted (restoring the flag so the step fails
   instead of swallowing the interrupt)."
  [delay-ms]
  (try
    (Thread/sleep (long delay-ms))
    true
    (catch InterruptedException _
      (.interrupt (Thread/currentThread))
      false)))

(defn- try-udp-step
  "Run one UDP tracker step (connect or announce) with BEP 15 retries,
   inside the tracker's overall budget.
   build-request maps a fresh transaction-id to {:ok bytes} | {:error ...};
   a refused build fails fast, since retrying a spec refusal never helps.
   Each attempt sends once, then keeps receiving until its wait runs out:
   a stray (action/transaction mismatch, e.g. a late duplicate of the
   previous attempt) is discarded and the attempt keeps waiting for the
   live reply; anything else unparseable fails the attempt at once.
   budget is {:deadline-ms :budget-ms}: one deadline shared across the
   tracker's connect and announce steps, so a dead tracker costs at most
   its budget however the steps split it. Socket waits and backoff sleeps
   are each capped to what remains; a spent budget fails the step without
   sending. Fresh transaction-id per attempt, first success wins.
   Returns {:ok parsed} or {:error fail-keyword :message ...} naming the
   step and the attempts."
  [network socket addr fail-keyword step-label action build-request parse-response tracker-url budget]
  (let [socket-timeout-ms (timeout-ms network :udp-timeout-ms)
        max-attempts (timeout-ms network :udp-max-attempts)
        base-delay-ms (timeout-ms network :udp-retry-base-delay-ms)
        {:keys [deadline-ms budget-ms]} budget]
    (loop [attempt 1
           last-unanswered "no response yet"]
      (let [remaining (- deadline-ms (System/currentTimeMillis))]
        (if (<= remaining 0)
          (let [spent (dec attempt)]
            {:error fail-keyword
             :message (str tracker-url ": " step-label " failed after "
                           (if (= 1 spent) "1 attempt" (str spent " attempts"))
                           " (tracker budget " budget-ms " ms exhausted): "
                           last-unanswered)})
          (let [txn-id (.nextInt (java.util.Random.))
                built (build-request txn-id)]
            (if (:error built)
              {:error fail-keyword
               :message (str tracker-url ": " step-label " request refused: " (:message built))}
              (let [attempt-start (System/currentTimeMillis)
                    ;; The attempt ends at its own wait or the tracker
                    ;; deadline, whichever comes first: one step cannot
                    ;; spend the other step's share of the budget.
                    attempt-deadline (min (+ attempt-start socket-timeout-ms) deadline-ms)
                    outcome (try
                              (udp-send! socket (:ok built) addr)
                              (loop []
                            ;; The clock is read on every turn: each receive
                            ;; waits only what the attempt still owns, so a
                            ;; stray storm cannot stretch one attempt past
                            ;; its wait, and the loop always terminates.
                            ;; The recur stays outside the inner try (recur
                            ;; cannot cross it): a stray returns a marker
                            ;; the if below turns back into a receive.
                                (let [remaining (- attempt-deadline
                                                   (System/currentTimeMillis))]
                                  (if (<= remaining 0)
                                    {:unanswered (str "no matching response in " socket-timeout-ms " ms")}
                                    (let [received (try
                                                     (let [response (udp-receive socket (min socket-timeout-ms remaining))
                                                           parsed (parse-response response {:action action
                                                                                            :transaction-id txn-id})]
                                                       (if (:error parsed)
                                                         (if (contains? stray-response-errors (:error parsed))
                                                           {:wait-more true}
                                                           {:unanswered (:message parsed)})
                                                         {:answered parsed}))
                                                     (catch SocketTimeoutException _
                                                       {:unanswered (str "no response in " socket-timeout-ms " ms")}))]
                                      (if (:wait-more received)
                                        (recur)
                                        received)))))
                              (catch Exception send-error
                                {:failed (.getMessage send-error)}))]
                (cond
                  (:answered outcome)
                  (:answered outcome)

                  (:failed outcome)
                  {:error fail-keyword
                   :message (str tracker-url ": " step-label " exchange failed: " (:failed outcome))}

                  (< attempt max-attempts)
                  ;; outcome is :unanswered here (answered and failed return
                  ;; above), so its note carries forward directly.
                  (if (sleep-retry-delay! (min (backoff-delay-ms base-delay-ms (dec attempt))
                                             ;; A negative sleep throws, so floor
                                             ;; at zero: the loop-top check then
                                             ;; fails the step on budget.
                                               (max 0 (- deadline-ms (System/currentTimeMillis)))))
                    (recur (inc attempt) (:unanswered outcome))
                    {:error fail-keyword
                     :message (str tracker-url ": " step-label " interrupted during retry backoff")})

                  :else
                  {:error fail-keyword
                   :message (str tracker-url ": " step-label " failed after "
                                 attempt " attempts: " (:unanswered outcome))})))))))))

(defn- try-udp-tracker
  "Try announcing to a UDP tracker. Returns {:ok peers} or {:error ...}.
   Both steps share one overall budget (:udp-tracker-budget-ms): a dead
   tracker costs at most its budget, however connect and announce split
   it, so sequential fallback trackers cannot stall one announce call
   for many minutes."
  [network tracker-url request]
  (try
    (let [uri (URI. tracker-url)
          ^String host (.getHost uri)
          port (let [p (.getPort uri)] (if (= p -1) 6969 p))
          addr (InetSocketAddress. host (int port))
          timeout (timeout-ms network :udp-timeout-ms)
          budget-ms (timeout-ms network :udp-tracker-budget-ms)
          budget {:deadline-ms (+ (System/currentTimeMillis) budget-ms)
                  :budget-ms budget-ms}
          socket (doto (DatagramSocket.) (.setSoTimeout timeout))]
      (try
        ;; Step 1: Connect. Builds are checked before unwrapping: a refused
        ;; build is a typed step error carrying the builder's message, never
        ;; an NPE downstream. Each attempt carries a fresh transaction-id
        ;; and parses against it; strays are discarded within the attempt
        ;; while timeouts back off (BEP 15) and re-send. Both steps share
        ;; the tracker's budget, computed once above.
        (let [connect-result (try-udp-step network socket addr
                                           :udp-connect-failed "connect" :connect
                                           (fn [txn-id] (tracker/build-udp-connect-request
                                                         {:transaction-id txn-id}))
                                           tracker/parse-udp-connect-response
                                           tracker-url budget)]
          (if (:error connect-result)
            connect-result
            (let [conn-id (:connection-id (:ok connect-result))
                  ;; Step 2: Announce
                  announce-result (try-udp-step network socket addr
                                                :udp-announce-failed "announce" :announce
                                                (fn [txn-id] (tracker/build-udp-announce-request
                                                              {:connection-id conn-id
                                                               :transaction-id txn-id
                                                               :info-hash (:info-hash request)
                                                               :peer-id (:peer-id request)
                                                               :downloaded (:downloaded request)
                                                               :left (:left request)
                                                               :uploaded (:uploaded request)
                                                               :event (:event request)
                                                               :num-want (or (:num-want request) 50)
                                                               :port (:port request)}))
                                                tracker/parse-udp-announce-response
                                                tracker-url budget)]
              (if (:error announce-result)
                announce-result
                (let [peers (:peers (:ok announce-result))]
                  {:ok (set (map tracker-peer->address peers))})))))
        (finally (.close socket))))
    (catch Exception e
      {:error :udp-failed :message (str tracker-url ": " (.getMessage e))})))

(defn- try-http-tracker
  "Try announcing to an HTTP tracker. Returns {:ok peers} or {:error ...}."
  [network tracker-url request]
  (let [url-result (tracker/build-http-announce-url tracker-url request)]
    (if (:error url-result)
      {:error :build-url-failed :message (:message url-result)}
      (let [http-result (try
                          (make-http-request (:ok url-result)
                                             (timeout-ms network :http-timeout-ms))
                          (catch Exception e
                            {:error (.getMessage e)}))]
        (if (:error http-result)
          {:error :http-failed :message (str tracker-url ": " (:error http-result))}
          (let [parse-result (tracker/parse-http-tracker-response (:ok http-result))]
            (if (:error parse-result)
              {:error :parse-failed :message (:message parse-result)}
              ;; A tracker rejection ({:ok {:success false}}) is an error
              ;; carrying the failure reason -- never a successful empty
              ;; set, which incremental callers would read as "no peers yet".
              (if (false? (:success (:ok parse-result)))
                {:error :tracker-rejected
                 :message (str tracker-url ": " (:failure-reason (:ok parse-result)))}
                (let [peers (:peers (:ok parse-result))
                      _ (log! network (str "[tracker] Raw peers sample: " (vec (take 3 peers))))
                      addresses (set (map tracker-peer->address peers))
                      _ (log! network (str "[tracker] Sample addresses: " (vec (take 3 addresses))))]
                  {:ok addresses})))))))))

(defn- try-single-tracker
  "Try announcing to a single tracker URL. Returns {:ok peers} or {:error ...}."
  [network tracker-url request]
  ;; Case-insensitive like the pick-tracker-order filter, so an admitted
  ;; uppercase UDP:// URL still routes to the UDP path.
  (if (str/starts-with? (str/lower-case tracker-url) "udp")
    (try-udp-tracker network tracker-url request)
    (try-http-tracker network tracker-url request)))

(defn- peer-port
  "The port this client advertises to trackers: the configured
   :peer-port, else the historical 6881. Checked at creation, so by
   here the value is always a valid TCP port."
  [network]
  (get (:config network) :peer-port 6881))

(defn- announce-request
  "Build the tracker request map for one download. Pure given the
   port: peer-id is the port's session-stable id, so every announce in
   one session shares it."
  [network torrent-metadata progress]
  {:info-hash (:info-hash torrent-metadata)
   :peer-id (network/peer-id network)
   :port (peer-port network)
   :uploaded 0
   :downloaded (:downloaded progress)
   :left (:left progress)
   :event :started
   :compact true
   :num-want 200})

(defrecord NetworkPort
           [config peer-connections randomness-port cached-peer-id]

  network/INetworkPort
  (connect-peer [network address]
    "Open TCP connection to a peer at the given address.
     Returns {:ok peer-data} or {:error reason :message msg}."
    (try
      (log! network (str "[connect] Attempting to connect to: " address))
      (let [parsed (peer-address/parse address)]
        (if (:error parsed)
          {:error :invalid-address :message (:message parsed)}
          (let [{:keys [host port]} (:ok parsed)
                _ (log! network (str "[connect-peer] host=" host " port=" port))
                socket (doto (Socket.)
                         (.connect (InetSocketAddress. ^String host (int port))
                                   (timeout-ms network :connect-timeout-ms))
                         (.setSoTimeout (timeout-ms network :socket-timeout-ms)))
                peer-data {:id address
                           :address address
                           :socket socket
                           :in (.getInputStream socket)
                           :out (.getOutputStream socket)}]
            (swap! (:peer-connections network) assoc address peer-data)
            {:ok peer-data})))
      (catch Exception e
        {:error :connect-failed :message (.getMessage e)})))

  (send-message [_ peer message]
    "Send a peer wire message to the connected peer.
     Returns {:ok :sent} or {:error reason :message msg}."
    (try
      (let [^java.io.OutputStream out (:out peer)]
        (.write out ^bytes message)
        (.flush out)
        {:ok :sent})
      (catch Exception e
        {:error :send-failed :message (.getMessage e)})))

  (receive-message [_ peer]
    "Receive the next peer wire protocol message from a peer.
     Reads 4-byte length prefix, then length bytes of payload.
     Returns {:ok peer-message} or {:error reason :message msg}."
    (try
      (let [in (:in peer)
            len-bytes (read-fully in 4)
            msg-len (utils/bytes-to-int32 len-bytes)]
        (if (zero? msg-len)
          {:ok (peer/->KeepAlive)}
          (let [payload (read-fully in msg-len)
                full-msg (utils/concat-bytes len-bytes payload)]
            (peer/parse-message full-msg))))
      (catch java.io.EOFException _
        {:error :disconnected :message "Peer disconnected"})
      (catch Exception e
        {:error :receive-failed :message (.getMessage e)})))

  (receive-handshake [_ peer]
    "Read a 68-byte peer handshake from the connection.
     Returns {:ok peer-handshake} or {:error reason :message msg}."
    (try
      (let [in (:in peer)
            handshake-bytes (read-fully in 68)]
        (peer/parse-handshake handshake-bytes))
      (catch java.net.SocketTimeoutException _
        {:error :timeout :message "Handshake read timed out"})
      (catch java.io.EOFException _
        {:error :disconnected :message "Peer disconnected during handshake"})
      (catch Exception e
        {:error :receive-failed :message (.getMessage e)})))

  (close-peer [network peer]
    "Close the connection to a peer gracefully."
    (try
      (when-let [^java.net.Socket socket (:socket peer)]
        (.close socket))
      (swap! (:peer-connections network) dissoc (:id peer))
      nil
      (catch Exception _ nil)))

  (peer-id [network]
    "This port's session-stable peer-id: minted once from the injected
     randomness port, then cached, so every announce and handshake in
     one session shares it. A new port mints a new id."
    (or @(:cached-peer-id network)
        (let [fresh (randomness/random-bytes (:randomness-port network) 20)]
          (reset! (:cached-peer-id network) fresh)
          fresh)))

  network/ITrackerPort
  (announce-to-url [network tracker-url request]
    "Announce to ONE tracker URL. The per-URL effect half of the fan-out
     policy: ordering (tracker/pick-tracker-order) and merging
     (tracker/combine-peers) stay pure so a coordinator loop can query
     URLs incrementally. Returns {:ok #{peer-address}} or {:error ...}."
    (try-single-tracker network tracker-url request))

  (announce [network torrent-metadata progress]
    "Announce to trackers and get a list of peers.
     Queries ALL tracker URLs and combines peers for maximum coverage.
     progress is {:downloaded bytes-on-disk :left bytes-remaining}, computed
     by the caller from the download record -- this port only transmits it.
     Returns {:ok #{peer-address}} or {:error reason :message msg}."
    (try
      (let [tracker-urls (tracker/pick-tracker-order torrent-metadata)]
        (if (empty? tracker-urls)
          {:error :no-tracker :message "No tracker URL available"}
          (let [request (announce-request network torrent-metadata progress)]
            ;; Query all trackers and combine peers. Success tracks
            ;; separately from the peer count: an announce that answers
            ;; with zero peers is a genuinely empty swarm, not an outage.
            (loop [urls tracker-urls
                   all-peers #{}
                   succeeded? false
                   last-error nil]
              (if (empty? urls)
                (if succeeded?
                  (do
                    (log! network (str "  Collected " (count all-peers) " unique peers from trackers"))
                    {:ok all-peers})
                  (or last-error
                      {:error :all-trackers-failed
                       :message "All trackers failed"}))
                (let [url (first urls)
                      _ (log! network (str "  Trying tracker: " url))
                      result (try-single-tracker network url request)]
                  (if (:ok result)
                    (do
                      (log! network (str "    Got " (count (:ok result)) " peers"))
                      (recur (rest urls) (tracker/combine-peers all-peers (:ok result)) true last-error))
                    (do
                      (log! network (str "    Failed: " (:message result)))
                      (recur (rest urls) all-peers succeeded? result)))))))))
      (catch Exception e
        {:error :tracker-error :message (.getMessage e)}))))

(defn create
  "Create a NetworkPort instance. Timeout opts are validated up front;
   present-but-invalid values throw instead of reaching the socket APIs.

   `:randomness-port` (an `IRandomnessPort`) is optional; absent means a
   fresh `SecureRandomRandomness` is constructed and used. Per ADR-0011:
   peer-id generation must go through an `IRandomnessPort`; the default
   keeps production call sites untouched while tests inject their own
   double via `:randomness-port`.

   The randomness port is stored on the record (not in `:config`) so the
   user-provided config stays exactly equal to the user's input, which
   the existing 'opts pass through' assertions depend on."
  ([]
   (create {}))
  ([opts]
   (let [explicit-port (:randomness-port opts)
         port (if (contains? opts :randomness-port)
                (do (when-not (satisfies? randomness/IRandomnessPort explicit-port)
                      (throw (ex-info (str "Invalid :randomness-port"
                                           ": expected IRandomnessPort, got "
                                           (pr-str explicit-port))
                                      {:key :randomness-port :value explicit-port})))
                    explicit-port)
                (randomness-impl/create))
         opts (dissoc opts :randomness-port)]
     (->NetworkPort (network/check-adapter-config opts) (atom {}) port (atom nil)))))
