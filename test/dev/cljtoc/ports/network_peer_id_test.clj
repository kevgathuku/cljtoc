(ns dev.cljtoc.ports.network-peer-id-test
  "Regression test for the protocol-level `peer-id` method added in
   response to PR #74 review.

   Before this slice, the call sites read `(:randomness-port network-port)`
   — a record-field access that breaks for any `reify` implementation of
   `INetworkPort` that does not happen to expose the same field. The
   protocol method `peer-id` is the contract; this test asserts that a
   custom reify impl is reachable through `INetworkPort`.

   Per PR #39's lesson (mock-only coverage never proves the real port
   dispatches): the reify impl here is its own thing — neither real nor
   mock — and proves the protocol is the boundary."
  (:require [clojure.test :refer [deftest testing is]]
            [dev.cljtoc.ports.network :as network]
            [dev.cljtoc.ports.network-impl :as network-impl]
            [dev.cljtoc.ports.randomness :as randomness]
            [dev.cljtoc.test-doubles.network :as mock-network]
            [dev.cljtoc.test-utils :as test-utils]
            [dev.cljtoc.utils :as utils]))

(defn- reify-randomness
  "Build a reify IRandomnessPort that returns `bytes` for any call."
  [bytes]
  (reify randomness/IRandomnessPort
    (random-bytes [_ n]
      (byte-array (take n bytes)))))

(defn- reify-network
  "Build a minimal reify INetworkPort whose peer-id delegates to the
   supplied randomness port. Other methods are stubs."
  [custom-randomness]
  (reify network/INetworkPort
    (peer-id [_] (randomness/random-bytes custom-randomness 20))
    (connect-peer [_ _] {:ok {}})
    (send-message [_ _ _] {:ok :sent})
    (receive-message [_ _] {:ok {:type :keep-alive}})
    (receive-handshake [_ _] {:ok {}})
    (close-peer [_ _] nil)))

(deftest inetworkport-peer-id-contract-test
  (testing "real NetworkPort: peer-id comes from the injected randomness port"
    (let [port (network-impl/create
                {:randomness-port
                 (test-utils/scripted-randomness
                  [[99 99 99 99 99 99 99 99 99 99
                    99 99 99 99 99 99 99 99 99 99]])})]
      (is (utils/bytes-equal? (byte-array (repeat 20 99))
                              (network/peer-id port)))))

  (testing "mock NetworkPort: peer-id comes from the injected randomness port"
    (let [port (mock-network/create
                {:randomness-port
                 (test-utils/scripted-randomness
                  [[11 22 33 44 55 66 77 88 99 0
                    11 22 33 44 55 66 77 88 99 0]])})]
      (is (utils/bytes-equal? (byte-array [11 22 33 44 55 66 77 88 99 0
                                           11 22 33 44 55 66 77 88 99 0])
                              (network/peer-id port)))))

  (testing "a custom reify INetworkPort can satisfy peer-id without a :randomness-port field"
    ;; The whole point of the protocol method: a port implementation
    ;; that does not expose :randomness-port (because it draws randomness
    ;; from somewhere else entirely) is still usable by callers. The
    ;; caller never reaches for a record field.
    (let [scripted [42 42 42 42 42 42 42 42 42 42
                    42 42 42 42 42 42 42 42 42 42]
          custom-randomness (reify-randomness scripted)
          custom-port (reify-network custom-randomness)]
      (is (utils/bytes-equal? (byte-array (repeat 20 42))
                              (network/peer-id custom-port))))))

(deftest peer-id-stable-per-session-test
  (testing "one port instance returns the same peer id on every call"
    (let [first-id [11 22 33 44 55 66 77 88 99 0
                    11 22 33 44 55 66 77 88 99 0]
          second-id [99 99 99 99 99 99 99 99 99 99
                     99 99 99 99 99 99 99 99 99 99]
          port (mock-network/create
                {:randomness-port
                 (test-utils/scripted-randomness [first-id second-id])})]
      (is (utils/bytes-equal? (byte-array first-id)
                              (network/peer-id port)))
      (is (utils/bytes-equal? (byte-array first-id)
                              (network/peer-id port))
          "a second announce in the same session must reuse the id, not consume fresh randomness")))

  (testing "two announces through one mock share the request peer id"
    (let [first-id [1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20]
          second-id [21 22 23 24 25 26 27 28 29 30 31 32 33 34 35 36 37 38 39 40]
          captured (atom [])
          port (mock-network/create
                {:randomness-port
                 (test-utils/scripted-randomness [first-id second-id])
                 :announce-to-url-capture captured
                 :announce-to-url-responses
                 {"http://tracker.example.com/announce" {:ok #{}}}})
          torrent {:info-hash (byte-array (repeat 20 7))
                   :announce "http://tracker.example.com/announce"}]
      (network/announce port torrent {:downloaded 0 :left 100})
      (network/announce port torrent {:downloaded 0 :left 100})
      (is (= 2 (count (filter #(= "http://tracker.example.com/announce" (:url %)) @captured)))
          "both announces reach our tracker (plus public fallbacks)")
      (is (utils/bytes-equal? (byte-array first-id)
                              (:peer-id (:request (first (filter #(= "http://tracker.example.com/announce" (:url %)) @captured))))))
      (is (let [ours (filter #(= "http://tracker.example.com/announce" (:url %)) @captured)]
            (utils/bytes-equal? (:peer-id (:request (first ours)))
                                (:peer-id (:request (second ours)))))
          "re-announces in one session present a stable peer"))))

(deftest peer-id-concurrent-first-use-test
  (testing "concurrent first calls draw once and share the id"
    (let [calls (atom 0)
          slow-randomness (reify randomness/IRandomnessPort
                            (random-bytes [_ n]
                              (let [k (swap! calls inc)]
                                (Thread/sleep 50)
                                (byte-array (repeat n (mod k 256))))))
          port (network-impl/create {:randomness-port slow-randomness})
          results (doall (pmap (fn [_] (vec (network/peer-id port)))
                               (range 8)))]
      (is (= 1 @calls)
          "one randomness draw for the port's lifetime, however many threads arrive first")
      (is (apply = results)
          "every concurrent first caller sees the same id"))))

(deftest peer-id-fresh-per-session-test
  (testing "a new port mints a new id"
    (let [first-id [1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20]
          second-id [21 22 23 24 25 26 27 28 29 30 31 32 33 34 35 36 37 38 39 40]
          scripted (test-utils/scripted-randomness [first-id second-id])
          first-port (mock-network/create {:randomness-port scripted})
          second-port (mock-network/create {:randomness-port scripted})]
      (is (utils/bytes-equal? (byte-array first-id)
                              (network/peer-id first-port)))
      (is (utils/bytes-equal? (byte-array second-id)
                              (network/peer-id second-port))
          "a new session (new port) must not reuse the old session's id")))

  (testing "the real port is stable per instance too"
    (let [first-id (vec (repeat 20 7))
          second-id (vec (repeat 20 9))
          port (network-impl/create
                {:randomness-port
                 (test-utils/scripted-randomness [first-id second-id])})]
      (is (utils/bytes-equal? (byte-array first-id)
                              (network/peer-id port)))
      (is (utils/bytes-equal? (byte-array first-id)
                              (network/peer-id port))
          "the real port must reuse its minted id like the mock does"))))

(deftest network-impl-create-with-randomness-port-test
  (testing "an absent :randomness-port defaults to a fresh SecureRandomRandomness"
    (let [port (network-impl/create)]
      (is (satisfies? randomness/IRandomnessPort (:randomness-port port)))))

  (testing "a present :randomness-port must satisfy IRandomnessPort"
    (is (thrown? Throwable (network-impl/create {:randomness-port "not a port"})))))