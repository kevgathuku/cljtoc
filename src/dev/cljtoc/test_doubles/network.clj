(ns dev.cljtoc.test-doubles.network
  "Mock network port for testing download orchestration.

   Provides predictable responses for testing without actual network I/O."
  (:require [dev.cljtoc.ports.network :as network]
            [dev.cljtoc.ports.randomness :as randomness]
            [dev.cljtoc.ports.randomness-impl :as randomness-impl]
            [dev.cljtoc.protocol.tracker :as tracker])
  (:import [java.util UUID]))

;; The mock mirrors the real port's byte paths here; fail the compile on
;; reflective calls so boxing never hides in the hot path.
(set! *warn-on-reflection* true)

(defrecord MockNetworkPort
           [config
            peers
            connected-peers
            closed-peers
            responses
            randomness-port
            cached-peer-id]

  network/INetworkPort
  (connect-peer [_ address]
    (let [response (:connect-response config)]
      (cond
        (fn? response) (response address)
        (some? response) response
        :else {:ok {:id (str address "/" (UUID/randomUUID))
                    :address address
                    :bitfield (:default-bitfield config)}})))

  (send-message [_ peer message]
    (when-let [on-send (:on-send config)]
      (on-send peer message))
    (get-in @responses [(:id peer) (:type message)] {:ok :sent}))

  (receive-message [_ _]
    (let [response (or (when-let [receive-queue (:receive-responses config)]
                         (let [[queued-responses _] (swap-vals! receive-queue rest)]
                           (first queued-responses)))
                       (get config :receive-default {:ok {:type :keep-alive}}))]
      ;; A {:throw true} response makes the read fail the way a broken socket
      ;; does: an exception, not an envelope. The peer worker treats that as
      ;; a crash, so the crash path stays drivable.
      (when (:throw response)
        (throw (ex-info "mock receive failed" {})))
      response))

  (receive-handshake [_ peer]
    (let [response (:handshake-response config)]
      (cond
        (fn? response) (response peer)
        (some? response) response
        :else {:ok {:info-hash (byte-array 20)
                    :peer-id (byte-array 20)}})))

  (close-peer [_ peer]
    (swap! closed-peers conj peer)
    nil)

  (peer-id [this]
    (or @(:cached-peer-id this)
        (let [fresh (randomness/random-bytes randomness-port 20)]
          (reset! (:cached-peer-id this) fresh)
          fresh)))

  network/ITrackerPort
  (announce-to-url [_ tracker-url request]
    (when-let [capture (:announce-to-url-capture config)]
      (swap! capture conj {:url tracker-url :request request}))
    (if-let [global-error (:announce-to-url-error config)]
      global-error
      (get (:announce-to-url-responses config) tracker-url
           {:ok (set (get config :mock-peers ["127.0.0.1:6881" "127.0.0.1:6882"]))})))

  (announce [this torrent-metadata progress]
    (when-let [capture (:announce-capture config)]
      (reset! capture {:torrent torrent-metadata :progress progress}))
    (if-let [announce-error (:announce-error config)]
      announce-error
      ;; Guard order mirrors the real port: resolve tracker-urls and
      ;; return :no-tracker before building the request, so the mock
      ;; never consumes randomness (via peer-id) when no tracker exists.
      (let [tracker-urls (tracker/pick-tracker-order torrent-metadata)]
        (if (empty? tracker-urls)
          {:error :no-tracker :message "No tracker URL available"}
          (let [request {:info-hash (:info-hash torrent-metadata)
                         :peer-id (network/peer-id this)
                         :port 6881
                         :uploaded 0
                         :downloaded (:downloaded progress)
                         :left (:left progress)
                         :event :started
                         :compact true
                         :num-want 200}]
            ;; Success tracks separately from the peer count, mirroring
            ;; the real port: empty answers are an empty swarm, not failure.
            (loop [urls tracker-urls
                   all-peers #{}
                   succeeded? false
                   last-error nil]
              (if (empty? urls)
                (if succeeded?
                  {:ok all-peers}
                  (or last-error
                      {:error :all-trackers-failed :message "All trackers failed"}))
                (let [result (network/announce-to-url this (first urls) request)]
                  (if (:ok result)
                    (recur (rest urls) (tracker/combine-peers all-peers (:ok result)) true last-error)
                    (recur (rest urls) all-peers succeeded? result)))))))))))

(defn create
  "Create a mock network port for testing.
   
   Options:
   - :connect-response - map or (fn [address]) returning {:ok peer-data}
     or {:error ...} for connect-peer (default: scripted success)
   - :default-bitfield - set of piece indices this mock peer has (default: #{0 1 2 3 4})
   - :mock-peers - vector of peer addresses returned per tracker URL
     (combined across URLs into a set, mirroring the real port)
   - :announce-to-url-responses - {tracker-url result} per-URL scripts,
     overriding :mock-peers for that URL only
   - :announce-to-url-error - error map every per-URL query returns
   - :announce-to-url-capture - atom conjed with {:url _ :request _} per query, in order
   - :announce-error - error map to return from announce instead of peers
   - :announce-capture - atom reset to {:torrent _ :progress _} on announce,
     so tests can assert the reported downloaded/left
   - :handshake-response - map or (fn [peer]) returning {:ok handshake}
     or {:error ...} for receive-handshake
   - :receive-responses - atom holding a seq of {:ok ...} / {:error ...}
     returned one per receive-message call; falls back to keep-alive
     once the queue is empty. A {:throw true} response throws instead of
     returning, the way a broken socket does
   - :receive-default - the response every read falls back to once the
     queue is empty (default: a keep-alive); {:throw true} makes every
     read fail like a broken socket
   - :on-send - (fn [peer message]) side effect run on every send-message
     call, so tests can observe effect timing (e.g. advance a mock clock)"
  ([]
   (create {}))
  ([config]
   (let [state (atom {:responses {}})
         closed (atom #{})
         randomness-port (get config :randomness-port (randomness-impl/create))
         config (dissoc config :randomness-port)]
     (->MockNetworkPort (network/check-adapter-config config) #{} state closed state randomness-port (atom nil)))))

(defn add-peer-response [mock-network peer-id message-type response]
  (swap! (:responses mock-network) assoc-in [peer-id message-type] response))

(defn add-connected-peer [mock-network peer]
  (swap! (:connected-peers mock-network) conj peer))

(defn closed-peers
  "Peer-data maps the mock was asked to close."
  [mock-network]
  @(:closed-peers mock-network))
