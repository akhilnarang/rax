package libtailnet

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/x509"
	"encoding/asn1"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"golang.org/x/crypto/ssh"
)

// SSHLogin says who to sign in as, how, and what Rax knows about the server.
// Exactly one of Password, PrivateKey and PhoneKey is set.
type SSHLogin struct {
	User     string
	Password string
	// PrivateKey is a private key in PEM or OpenSSH form, and Passphrase the
	// passphrase that protects it, if any.
	PrivateKey string
	Passphrase string
	// PhoneKey is the public half of the phone's own key, in PKIX DER form.
	// The SSHSigner passed with it signs with the private half.
	PhoneKey []byte
	// HostKey is the server's host key in authorized_keys form from an
	// earlier connection. Empty means the server is new, and the key it shows
	// is accepted.
	HostKey string
	// Socket is the path of Rex's socket on the server. Empty means asking Rex
	// on the server, as rex -S ssh://... does.
	Socket string
}

// SSHSigner is implemented in Kotlin with the phone's key in Android's
// keystore, which never hands out the private key.
type SSHSigner interface {
	// Sign returns an ASN.1 DER ECDSA signature of data, hashed with SHA-256.
	Sign(data []byte) ([]byte, error)
}

// SSHHostKeys is told the host key of each server as soon as Rax has signed
// in to it, before Rex is looked for on the computer, so that the key of a
// new server can be saved also when finding or starting Rex fails.
type SSHHostKeys interface {
	// SignedIn gets the key the server showed, in authorized_keys form. jump
	// is set for the jump host.
	SignedIn(jump bool, hostKey string) error
}

// tellHostKey gives keys, which can be nil, the host key of a server Rax has
// signed in to.
func tellHostKey(keys SSHHostKeys, jump bool, hostKey string) {
	if keys == nil {
		return
	}
	if err := keys.SignedIn(jump, hostKey); err != nil {
		logWarnf("passing on the host key: %v", err)
	}
}

// Error messages start with one of these, errTimeout or errUnreachable, so
// Kotlin can tell the user why. An error about the jump host starts with
// sshErrJump before that word.
const (
	sshErrAuth    = "auth: "
	sshErrHostKey = "hostkey: "
	sshErrNoRex   = "norex: "
	sshErrRex     = "rex: "
	sshErrSSH     = "ssh: "
	// sshErrRefused: nothing listens on the port.
	sshErrRefused = "refused: "
	// sshErrMethod: the server does not allow the way Rax signs in. The rest
	// lists the methods it allows, separated by commas.
	sshErrMethod = "method: "
	// sshErrInteractive: the server asks for more than the password or the
	// key, such as a one-time code.
	sshErrInteractive = "interactive: "
	// sshErrForward: the jump host could not connect to the computer. The rest
	// is the jump host's reason.
	sshErrForward = "forward: "
	// sshErrBlocked: the jump host does not allow connections through it.
	sshErrBlocked = "blocked: "
	// sshErrNoSecret: what Rax was given to sign in with cannot be used, such
	// as a private key without its passphrase. The server was not asked.
	sshErrNoSecret = "nosecret: "
	sshErrJump     = "jump: "
)

const (
	// Like rex -S ssh://..., which runs ssh with ServerAliveCountMax=3.
	sshKeepaliveMissed = 3
	// An SSH connection with no stream to Rex closes after this long, like
	// the ControlPersist=10 of rex -S ssh://...
	sshIdleClose = 10 * time.Second
)

// sshKeepalive is how often each SSH connection checks that the server still
// answers. changed is closed and replaced when the interval changes, so the
// connections that wait on it start their wait again.
var sshKeepalive = struct {
	sync.Mutex
	interval time.Duration
	changed  chan struct{}
}{
	// Like rex -S ssh://..., which runs ssh with ServerAliveInterval=15.
	interval: 15 * time.Second,
	changed:  make(chan struct{}),
}

// SetSSHKeepalive sets how often every SSH connection, open ones included,
// checks that the server still answers. A connection ends after
// sshKeepaliveMissed checks in a row get no answer.
func SetSSHKeepalive(intervalMillis int32) {
	d := time.Duration(intervalMillis) * time.Millisecond
	sshKeepalive.Lock()
	defer sshKeepalive.Unlock()
	if d <= 0 || d == sshKeepalive.interval {
		return
	}
	sshKeepalive.interval = d
	close(sshKeepalive.changed)
	sshKeepalive.changed = make(chan struct{})
}

func keepaliveInterval() (time.Duration, <-chan struct{}) {
	sshKeepalive.Lock()
	defer sshKeepalive.Unlock()
	return sshKeepalive.interval, sshKeepalive.changed
}

// rexOnServer is a shell loop that runs the first rex it finds on the server
// as "$rex" ARGS. rex -S ssh://... looks on the PATH and in ~/.local/bin.
// The path inside Rex.app is for a Mac, whose rex is on the PATH only in
// shells that Rex opens, and not in the shell an SSH command runs in.
func rexOnServer(args string) string {
	return `for rex in rex ~/.local/bin/rex "$HOME/Library/Application Support/com.superlogical.rex/RexServer/Versions/Current/Rex Server.app/Contents/MacOS/rex"; do
  if command -v "$rex" >/dev/null 2>&1; then ` + args + `
  fi
done
exit 127`
}

// rexStatusCommand starts Rex on the server unless REX_AUTOSTART turns that
// off there, and prints its status as JSON, as rex -S ssh://... does.
var rexStatusCommand = shellCommand(rexOnServer(
	`case "${REX_AUTOSTART-}" in ""|1|t|T|true|TRUE|True) exec "$rex" server start --json;; *) exec "$rex" server status --json;; esac`))

// shellCommand runs script with sh, whatever the user's login shell is.
func shellCommand(script string) string { return "sh -c " + shellQuote(script) }

func shellQuote(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

// SSHConn is a signed-in SSH connection to a computer that runs Rex. Each
// stream to Rex is a channel of it.
type SSHConn struct {
	client  *ssh.Client
	hostKey string
	socket  string
	// jump is the connection to the jump host that client goes through, or nil.
	jump *ssh.Client

	mu sync.Mutex
	// streams counts open streams to Rex. With none, idle closes the
	// connection after sshIdleClose.
	streams int
	idle    *time.Timer

	closed    chan struct{}
	closeOnce sync.Once
}

// ConnectSSH connects to port on addrs and signs in. addrs is a name when
// viaTailnet is set, which dials through the node, and otherwise addresses
// separated by spaces, dialed as dialFirst does. Unless login.Socket is set,
// it then asks Rex on the server where its socket is. keys, if not nil, gets
// the server's host key once Rax has signed in.
func (h *DialHandle) ConnectSSH(addrs string, port int32, viaTailnet bool, timeoutMillis int32, login *SSHLogin, signer SSHSigner, keys SSHHostKeys) (*SSHConn, error) {
	ctx, cancel := h.withTimeout(timeoutMillis)
	defer cancel()
	raw, err := sshDial(ctx, addrs, port, viaTailnet)
	if err != nil {
		return nil, err
	}
	c, err := signIn(ctx, raw, login, signer)
	if err != nil {
		return nil, err
	}
	tellHostKey(keys, false, c.hostKey)
	return c.start(ctx, login)
}

// ConnectSSHJump signs in to the jump host on jumpPort of jumpAddrs, which
// are given as for ConnectSSH, and through it to host on port, as ssh -J
// does. The jump host looks host up, so it can be a name only the jump host
// knows. signer signs for both logins that use the phone's key. keys, if not
// nil, gets the host key of each of them once Rax has signed in to it.
func (h *DialHandle) ConnectSSHJump(jumpAddrs string, jumpPort int32, jump *SSHLogin, host string, port int32, viaTailnet bool, timeoutMillis int32, login *SSHLogin, signer SSHSigner, keys SSHHostKeys) (*SSHConn, error) {
	ctx, cancel := h.withTimeout(timeoutMillis)
	defer cancel()
	raw, err := sshDial(ctx, jumpAddrs, jumpPort, viaTailnet)
	if err != nil {
		return nil, jumpError(err)
	}
	j, err := signIn(ctx, raw, jump, signer)
	if err != nil {
		return nil, jumpError(err)
	}
	tellHostKey(keys, true, j.hostKey)
	conn, err := j.client.DialContext(ctx, "tcp", net.JoinHostPort(host, strconv.Itoa(int(port))))
	if err != nil {
		j.client.Close()
		return nil, forwardError(ctx, err)
	}
	// conn is a channel on the jump host's connection, which takes no
	// deadline and does not wake a pending read when closed, so a jump host
	// that goes quiet would hold the sign-in past the timeout. Closing the
	// whole connection when the timeout or a cancel comes ends it.
	stopJump := context.AfterFunc(ctx, func() { j.client.Close() })
	c, err := signIn(ctx, conn, login, signer)
	if err != nil {
		stopJump()
		j.client.Close()
		return nil, err
	}
	tellHostKey(keys, false, c.hostKey)
	c.jump = j.client
	c, err = c.start(ctx, login)
	stopJump()
	return c, err
}

func signIn(ctx context.Context, raw net.Conn, login *SSHLogin, signer SSHSigner) (*SSHConn, error) {
	auth, err := sshAuth(login, signer)
	if err != nil {
		raw.Close()
		return nil, err
	}
	return sshHandshake(ctx, raw, login, auth)
}

// start finds Rex's socket unless login names it, and starts the keepalive
// and the idle timer.
func (c *SSHConn) start(ctx context.Context, login *SSHLogin) (*SSHConn, error) {
	c.socket = login.Socket
	if c.socket == "" {
		var err error
		if c.socket, err = c.findSocket(ctx); err != nil {
			c.Close()
			return nil, err
		}
	}
	go c.keepalive()
	// A connection whose socket went away ends at once, so the next stream
	// signs in again instead of failing on it until the keepalive notices.
	go func() {
		c.client.Wait()
		c.Close()
	}()
	c.mu.Lock()
	c.startIdle()
	c.mu.Unlock()
	return c, nil
}

// jumpError marks err as one about the jump host.
func jumpError(err error) error { return errors.New(sshErrJump + err.Error()) }

// forwardError says why the jump host did not connect to the computer.
func forwardError(ctx context.Context, err error) error {
	var open *ssh.OpenChannelError
	switch {
	case errors.As(err, &open) && open.Reason == ssh.Prohibited:
		return errors.New(sshErrBlocked + open.Message)
	case errors.As(err, &open):
		return errors.New(sshErrForward + open.Message)
	case ctx.Err() != nil || isTimeout(err):
		return errors.New(errTimeout + err.Error())
	}
	return errors.New(sshErrSSH + err.Error())
}

func sshAuth(login *SSHLogin, signer SSHSigner) ([]ssh.AuthMethod, error) {
	switch {
	case login.Password != "":
		// Many servers, macOS among them, ask for the password through
		// keyboard-interactive instead of the password method.
		return []ssh.AuthMethod{
			ssh.Password(login.Password),
			ssh.KeyboardInteractive(passwordChallenge(login.Password)),
		}, nil
	case login.PrivateKey != "":
		s, err := parsePrivateKey(login.PrivateKey, login.Passphrase)
		if err != nil {
			return nil, errors.New(sshErrNoSecret + err.Error())
		}
		return []ssh.AuthMethod{ssh.PublicKeys(s)}, nil
	case len(login.PhoneKey) > 0:
		if signer == nil {
			return nil, errors.New(sshErrNoSecret + "no signer for the phone's key")
		}
		pub, err := phonePublicKey(login.PhoneKey)
		if err != nil {
			return nil, errors.New(sshErrNoSecret + err.Error())
		}
		return []ssh.AuthMethod{ssh.PublicKeys(&phoneSigner{pub: pub, sign: signer})}, nil
	}
	return nil, errors.New(sshErrNoSecret + "no way to sign in")
}

var (
	// errAsksMore is a keyboard-interactive question that is not the password.
	errAsksMore = errors.New("the server asks for more than the password")
	// errAsksAgain is a keyboard-interactive round that asks for the password
	// again, after it was not accepted.
	errAsksAgain = errors.New("the server asks for the password again")
)

// passwordChallenge answers the keyboard-interactive rounds of one sign-in
// with a password. Only the first round that asks something gets the
// password, as passwordAnswers gives it. A later round that asks the same
// questions again did not accept it, and one that asks other questions, such
// as for a one-time code, asks for more than the password.
func passwordChallenge(password string) ssh.KeyboardInteractiveChallenge {
	var asked []string
	return func(_, _ string, questions []string, echos []bool) ([]string, error) {
		switch {
		case len(questions) == 0:
			return nil, nil
		case asked == nil:
			asked = questions
			return passwordAnswers(password, questions, echos)
		case slices.Equal(questions, asked):
			return nil, errAsksAgain
		}
		return nil, fmt.Errorf("%w: %q", errAsksMore, questions[0])
	}
}

// passwordAnswers answers a keyboard-interactive round that asks only for
// hidden input, such as "Password:", with the password. An empty round, which
// some servers send before the real one, gets no answers. A second hidden
// question in the same round, or a question shown as typed, is not the
// password, such as a one-time code.
func passwordAnswers(password string, questions []string, echos []bool) ([]string, error) {
	answers := make([]string, len(questions))
	for i, q := range questions {
		if echos[i] || i > 0 {
			return nil, fmt.Errorf("%w: %q", errAsksMore, q)
		}
		answers[i] = password
	}
	return answers, nil
}

// authMethods lists the SSH methods that sshAuth uses for login.
func authMethods(login *SSHLogin) []string {
	if login.Password != "" {
		return []string{"password", "keyboard-interactive"}
	}
	return []string{"publickey"}
}

var (
	errNeedsPassphrase = errors.New("the key needs its passphrase")
	errWrongPassphrase = errors.New("the passphrase is wrong")
)

func parsePrivateKey(text, passphrase string) (ssh.Signer, error) {
	s, err := ssh.ParsePrivateKey([]byte(text))
	var missing *ssh.PassphraseMissingError
	if errors.As(err, &missing) {
		if passphrase == "" {
			return nil, errNeedsPassphrase
		}
		s, err = ssh.ParsePrivateKeyWithPassphrase([]byte(text), []byte(passphrase))
		if errors.Is(err, x509.IncorrectPasswordError) {
			return nil, errWrongPassphrase
		}
	}
	if err != nil {
		return nil, fmt.Errorf("the key cannot be read: %w", err)
	}
	return s, nil
}

// CheckPrivateKey returns "" when text is a private key that passphrase
// opens, "passphrase" when the key needs a passphrase and none was given,
// "wrong_passphrase", or "invalid".
func CheckPrivateKey(text, passphrase string) string {
	_, err := parsePrivateKey(text, passphrase)
	switch {
	case err == nil:
		return ""
	case errors.Is(err, errNeedsPassphrase):
		return "passphrase"
	case errors.Is(err, errWrongPassphrase):
		return "wrong_passphrase"
	}
	return "invalid"
}

func phonePublicKey(pkix []byte) (ssh.PublicKey, error) {
	key, err := x509.ParsePKIXPublicKey(pkix)
	if err != nil {
		return nil, fmt.Errorf("the phone's key cannot be read: %w", err)
	}
	ec, ok := key.(*ecdsa.PublicKey)
	if !ok {
		return nil, fmt.Errorf("the phone's key is a %T, not an ECDSA key", key)
	}
	return ssh.NewPublicKey(ec)
}

// PhoneKeyLine returns the line for ~/.ssh/authorized_keys that lets in
// the phone's key, given in PKIX DER form.
func PhoneKeyLine(pkix []byte, comment string) (string, error) {
	pub, err := phonePublicKey(pkix)
	if err != nil {
		return "", err
	}
	return keyLine(pub, comment), nil
}

// PrivateKeyLine returns the line for ~/.ssh/authorized_keys that lets in
// the private key in text, which passphrase opens.
func PrivateKeyLine(text, passphrase, comment string) (string, error) {
	signer, err := parsePrivateKey(text, passphrase)
	if err != nil {
		return "", err
	}
	return keyLine(signer.PublicKey(), comment), nil
}

func keyLine(key ssh.PublicKey, comment string) string {
	line := authorizedKey(key)
	if comment != "" {
		line += " " + comment
	}
	return line
}

// phoneSigner signs through Kotlin with a P-256 key in Android's keystore.
type phoneSigner struct {
	pub  ssh.PublicKey
	sign SSHSigner
}

func (s *phoneSigner) PublicKey() ssh.PublicKey { return s.pub }

func (s *phoneSigner) Sign(_ io.Reader, data []byte) (*ssh.Signature, error) {
	der, err := s.sign.Sign(data)
	if err != nil {
		return nil, err
	}
	var sig struct{ R, S *big.Int }
	if rest, err := asn1.Unmarshal(der, &sig); err != nil || len(rest) > 0 {
		return nil, errors.New("the keystore returned a signature that cannot be read")
	}
	// An SSH ECDSA signature is the two numbers as mpints (RFC 5656 3.1.2).
	return &ssh.Signature{Format: s.pub.Type(), Blob: ssh.Marshal(sig)}, nil
}

func sshDial(ctx context.Context, addrs string, port int32, viaTailnet bool) (net.Conn, error) {
	if viaTailnet {
		return dialNode(ctx, addrs, port)
	}
	var list []string
	for _, a := range strings.Fields(addrs) {
		list = append(list, net.JoinHostPort(a, strconv.Itoa(int(port))))
	}
	var d net.Dialer
	return dialFirst(ctx, list, func(ctx context.Context, addr string) (net.Conn, error) {
		return d.DialContext(ctx, "tcp", addr)
	})
}

// sshDialStagger is how long a dial has before the next address is dialed
// too, as RFC 8305 (Happy Eyeballs) does.
const sshDialStagger = 250 * time.Millisecond

// dialFirst dials addrs in order, each sshDialStagger after the one before
// or as soon as the one before fails, and returns the first connection made.
// The other dials are cancelled, and a connection one of them still makes is
// closed. When every dial fails, the error says that the port was refused if
// any address refused it, and otherwise is the last address's error.
func dialFirst(ctx context.Context, addrs []string, dial func(context.Context, string) (net.Conn, error)) (net.Conn, error) {
	if len(addrs) == 0 {
		return nil, errors.New(errUnreachable + "no address")
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	type result struct {
		index int
		conn  net.Conn
		err   error
	}
	results := make(chan result, len(addrs))
	started, pending := 0, 0
	stagger := time.NewTimer(sshDialStagger)
	defer stagger.Stop()
	// Dials the next address, and the one after it sshDialStagger later.
	start := func() {
		i := started
		started++
		pending++
		stagger.Reset(sshDialStagger)
		go func() {
			conn, err := dial(ctx, addrs[i])
			if err != nil {
				err = dialError(addrs[i], err)
			}
			results <- result{i, conn, err}
		}()
	}
	start()
	errs := make([]error, len(addrs))
	for pending > 0 {
		var next <-chan time.Time
		if started < len(addrs) {
			next = stagger.C
		}
		select {
		case r := <-results:
			pending--
			if r.err == nil {
				cancel()
				go func(n int) {
					for ; n > 0; n-- {
						if late := <-results; late.conn != nil {
							late.conn.Close()
						}
					}
				}(pending)
				return r.conn, nil
			}
			errs[r.index] = r.err
			if started < len(addrs) {
				start()
			}
		case <-next:
			start()
		}
	}
	for _, err := range errs {
		if err != nil && strings.HasPrefix(err.Error(), sshErrRefused) {
			return nil, err
		}
	}
	return nil, errs[len(errs)-1]
}

// dialError says why connecting to addr failed: refused, timed out or
// unreachable.
func dialError(addr string, err error) error {
	if errors.Is(err, syscall.ECONNREFUSED) {
		return fmt.Errorf("%sconnecting to %s: %w", sshErrRefused, addr, err)
	}
	return connectError(addr, err)
}

func sshHandshake(ctx context.Context, raw net.Conn, login *SSHLogin, auth []ssh.AuthMethod) (*SSHConn, error) {
	// A saved key that cannot be read stays nil, and counts as changed.
	var known ssh.PublicKey
	if login.HostKey != "" {
		known, _, _, _, _ = ssh.ParseAuthorizedKey([]byte(login.HostKey))
	}
	var seen string
	changed := false
	// What the server said it allows when it turned down a method, and
	// whether it took one and asked for another, as with a key and a code.
	var allowed []string
	partial := false
	config := &ssh.ClientConfig{
		User: login.User,
		Auth: auth,
		HostKeyCallback: func(_ string, _ net.Addr, key ssh.PublicKey) error {
			seen = authorizedKey(key)
			if login.HostKey != "" && (known == nil || !bytes.Equal(known.Marshal(), key.Marshal())) {
				changed = true
				return errors.New("the host key changed")
			}
			return nil
		},
		AuthCallback: func(a *ssh.ClientAuthContext) (ssh.AuthMethod, error) {
			allowed = a.AllowedMethods
			partial = partial || len(a.PartialSuccessMethods) > 0
			return nil, nil
		},
	}
	if known != nil {
		config.HostKeyAlgorithms = hostKeyAlgorithms(known.Type())
	}

	// The handshake has no context, so a deadline and a watcher bound it.
	if dl, ok := ctx.Deadline(); ok {
		raw.SetDeadline(dl)
	}
	stop := context.AfterFunc(ctx, func() { raw.Close() })
	sc, chans, reqs, err := ssh.NewClientConn(raw, "", config)
	stopped := stop()
	if err == nil && !stopped {
		sc.Close()
		err = ctx.Err()
	}
	if err != nil {
		raw.Close()
		switch {
		case changed:
			return nil, errors.New(sshErrHostKey + seen)
		case errors.Is(err, errAsksMore) || partial:
			return nil, errors.New(sshErrInteractive + err.Error())
		case errors.Is(err, errAsksAgain):
			return nil, errors.New(sshErrAuth + err.Error())
		case strings.Contains(err.Error(), "unable to authenticate"):
			if len(allowed) > 0 && !slices.ContainsFunc(authMethods(login), func(m string) bool { return slices.Contains(allowed, m) }) {
				return nil, errors.New(sshErrMethod + strings.Join(allowed, ","))
			}
			return nil, errors.New(sshErrAuth + err.Error())
		case ctx.Err() != nil || isTimeout(err):
			return nil, errors.New(errTimeout + err.Error())
		}
		return nil, errors.New(sshErrSSH + err.Error())
	}
	raw.SetDeadline(time.Time{})
	return &SSHConn{
		client:  ssh.NewClient(sc, chans, reqs),
		hostKey: seen,
		closed:  make(chan struct{}),
	}, nil
}

func authorizedKey(key ssh.PublicKey) string {
	return strings.TrimSpace(string(ssh.MarshalAuthorizedKey(key)))
}

// hostKeyAlgorithms lists the signature algorithms of the host key type
// keyType, which Rax saved for a server, and then the other algorithms Rax
// supports. A server with several host keys then shows the key Rax saved
// each time, and a server that no longer has a key of that type shows
// another one, which counts as changed, so the user can trust it.
func hostKeyAlgorithms(keyType string) []string {
	var first []string
	switch keyType {
	case ssh.KeyAlgoRSA:
		first = []string{ssh.KeyAlgoRSASHA512, ssh.KeyAlgoRSASHA256, ssh.KeyAlgoRSA}
	case ssh.CertAlgoRSAv01:
		first = []string{ssh.CertAlgoRSASHA512v01, ssh.CertAlgoRSASHA256v01, ssh.CertAlgoRSAv01}
	default:
		first = []string{keyType}
	}
	rest := slices.DeleteFunc(ssh.SupportedAlgorithms().HostKeys, func(a string) bool { return slices.Contains(first, a) })
	return append(first, rest...)
}

// findSocket runs Rex on the server, which starts it if needed, and returns
// the path of its socket from the status it prints.
func (c *SSHConn) findSocket(ctx context.Context) (string, error) {
	s, err := c.client.NewSession()
	if err != nil {
		return "", errors.New(sshErrSSH + err.Error())
	}
	defer s.Close()
	var out, errOut bytes.Buffer
	s.Stdout = &out
	s.Stderr = &errOut
	done := make(chan error, 1)
	go func() { done <- s.Run(rexStatusCommand) }()
	select {
	case err = <-done:
	case <-ctx.Done():
		return "", errors.New(errTimeout + "waiting for Rex on the server")
	}
	if err != nil {
		var exit *ssh.ExitError
		if errors.As(err, &exit) && exit.ExitStatus() == 127 {
			return "", errors.New(sshErrNoRex + "rex was not found on the server")
		}
		msg := strings.TrimSpace(errOut.String())
		if msg == "" {
			msg = err.Error()
		}
		return "", errors.New(sshErrRex + msg)
	}
	return socketFromStatus(out.Bytes())
}

// socketFromStatus reads the path of the server's socket from the JSON that
// rex server start --json and rex server status --json print.
func socketFromStatus(status []byte) (string, error) {
	var st struct {
		Endpoint string `json:"endpoint"`
	}
	if err := json.Unmarshal(status, &st); err != nil {
		return "", fmt.Errorf("%sthe server's status cannot be read: %w", sshErrRex, err)
	}
	u, err := url.Parse(st.Endpoint)
	if err != nil || u.Scheme != "unix" || u.Path == "" {
		return "", fmt.Errorf("%sthe server listens on %q, which is not a Unix socket", sshErrRex, st.Endpoint)
	}
	return u.Path, nil
}

// open opens a stream to Rex's socket on the server.
func (c *SSHConn) open(ctx context.Context) (net.Conn, error) {
	type result struct {
		conn net.Conn
		err  error
	}
	got := make(chan result, 1)
	go func() {
		conn, err := c.client.Dial("unix", c.socket)
		var refused *ssh.OpenChannelError
		if errors.As(err, &refused) {
			// rex -S ssh://... runs rex __internal dial-stdio on the server
			// where the forward is refused. OpenSSH refuses a forward that its
			// settings forbid the same way as one to a socket that is gone for
			// a moment, as while Rex restarts, so each stream tries the forward
			// first.
			conn, err = c.dialStdio()
		} else {
			err = lostOr(err)
		}
		got <- result{conn, err}
	}()
	select {
	case r := <-got:
		var lost connectionLost
		if errors.As(r.err, &lost) {
			// The connection went away, as when the phone drops its sockets
			// while it sleeps, so it ends, and the next stream signs in again.
			c.Close()
			return nil, errors.New(errUnreachable + "the SSH connection was lost: " + lost.error.Error())
		}
		if r.err != nil {
			return nil, errors.New(sshErrSSH + r.err.Error())
		}
		c.mu.Lock()
		c.streams++
		if c.idle != nil {
			c.idle.Stop()
			c.idle = nil
		}
		c.mu.Unlock()
		return &stream{Conn: r.conn, onClose: c.streamClosed}, nil
	case <-ctx.Done():
		// A channel that does not open in time is on a connection that went
		// away without a word, so it ends, and the next stream signs in again.
		c.Close()
		go func() {
			if r := <-got; r.conn != nil {
				r.conn.Close()
			}
		}()
		return nil, errors.New(errTimeout + "opening a stream to Rex")
	}
}

// connectionLost is an error from opening a channel that says the connection
// itself is gone, as opposed to the server refusing the channel.
type connectionLost struct{ error }

// lostOr marks err from opening a channel as connectionLost unless the server
// answered it.
func lostOr(err error) error {
	var answered *ssh.OpenChannelError
	if err == nil || errors.As(err, &answered) {
		return err
	}
	return connectionLost{err}
}

func (c *SSHConn) dialStdio() (net.Conn, error) {
	s, err := c.client.NewSession()
	if err != nil {
		return nil, lostOr(err)
	}
	stdin, err := s.StdinPipe()
	if err != nil {
		s.Close()
		return nil, err
	}
	stdout, err := s.StdoutPipe()
	if err != nil {
		s.Close()
		return nil, err
	}
	cmd := shellCommand(rexOnServer(`exec "$rex" -S ` + shellQuote("unix://"+(&url.URL{Path: c.socket}).EscapedPath()) + ` __internal dial-stdio`))
	if err := s.Start(cmd); err != nil {
		s.Close()
		return nil, err
	}
	return &stdioConn{s: s, stdin: stdin, stdout: stdout}, nil
}

func (c *SSHConn) streamClosed() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.streams--
	c.startIdle()
}

// startIdle closes the connection after sshIdleClose when no stream is open.
// c.mu must be held.
func (c *SSHConn) startIdle() {
	if c.streams > 0 || c.idle != nil {
		return
	}
	var t *time.Timer
	t = time.AfterFunc(sshIdleClose, func() {
		c.mu.Lock()
		idle := c.idle == t && c.streams == 0
		c.mu.Unlock()
		if idle {
			c.Close()
		}
	})
	c.idle = t
}

// keepalive closes the connection when the server stops answering.
func (c *SSHConn) keepalive() {
	missed := 0
	for {
		every, changed := keepaliveInterval()
		t := time.NewTimer(untilTick(time.Now(), every))
		select {
		case <-c.closed:
			t.Stop()
			return
		case <-changed:
			t.Stop()
			continue
		case <-t.C:
		}
		answered := make(chan bool, 1)
		go func() {
			_, _, err := c.client.SendRequest("keepalive@openssh.com", true, nil)
			answered <- err == nil
		}()
		ok := false
		select {
		case ok = <-answered:
		case <-time.After(every):
		case <-c.closed:
			return
		}
		if ok {
			missed = 0
		} else if missed++; missed >= sshKeepaliveMissed {
			c.Close()
			return
		}
	}
}

// untilTick returns how long it is from now to the next multiple of every on
// the clock. Connections that wait for it with the same interval send their
// keepalives at the same moment, so the phone's radio wakes once for all of
// them.
func untilTick(now time.Time, every time.Duration) time.Duration {
	return now.Truncate(every).Add(every).Sub(now)
}

// Closed reports whether the connection ended. A closed connection opens no
// more streams.
func (c *SSHConn) Closed() bool {
	select {
	case <-c.closed:
		return true
	default:
		return false
	}
}

// Close ends the connection and every stream on it.
func (c *SSHConn) Close() {
	c.closeOnce.Do(func() {
		close(c.closed)
		c.client.Close()
		if c.jump != nil {
			c.jump.Close()
		}
	})
}

// stream is one connection to Rex, which tells its SSHConn when it closes.
type stream struct {
	net.Conn
	once    sync.Once
	onClose func()
}

func (s *stream) Close() error {
	err := s.Conn.Close()
	s.once.Do(s.onClose)
	return err
}

func (s *stream) CloseWrite() error {
	if cw, ok := s.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return errors.New("cannot close only the write side")
}

// stdioConn is a stream to Rex through the input and output of a command on
// the server.
type stdioConn struct {
	s      *ssh.Session
	stdin  io.WriteCloser
	stdout io.Reader
}

func (c *stdioConn) Read(b []byte) (int, error)  { return c.stdout.Read(b) }
func (c *stdioConn) Write(b []byte) (int, error) { return c.stdin.Write(b) }
func (c *stdioConn) CloseWrite() error           { return c.stdin.Close() }
func (c *stdioConn) Close() error                { return c.s.Close() }

func (c *stdioConn) LocalAddr() net.Addr              { return stdioAddr{} }
func (c *stdioConn) RemoteAddr() net.Addr             { return stdioAddr{} }
func (c *stdioConn) SetDeadline(time.Time) error      { return nil }
func (c *stdioConn) SetReadDeadline(time.Time) error  { return nil }
func (c *stdioConn) SetWriteDeadline(time.Time) error { return nil }

type stdioAddr struct{}

func (stdioAddr) Network() string { return "ssh" }
func (stdioAddr) String() string  { return "rex dial-stdio" }
